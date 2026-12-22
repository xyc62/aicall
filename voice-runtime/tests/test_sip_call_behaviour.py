"""Outbound call behaviour aligned with aisip: the barge-in gate, the opening gate, voice onset, the stream that
never stops and the farewell that always plays out."""
from __future__ import annotations

import asyncio
import math
import struct
import sys
import time
from pathlib import Path
from types import SimpleNamespace

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import app.call_executor as call_executor_module
import app.sip_ua as sip_ua
from app.media_engines import PCM_RATE, pcm16_rms
from app.sip_ua import pcmu_encode
from fake_sip_server import PacketSink
from test_sip_ua import Harness, wait_playback_idle, wait_until

LOUD = 3000.0   # tone amplitude: rms of about 2100, five times the 420 threshold, so a real interruption
WEAK = 700.0    # rms of about 495: over the threshold but under twice of it, so it has to last 420 ms
SILENCE = bytes(320)  # one 20 ms frame


def _tone(amplitude: float) -> bytes:
    """One 20 ms frame of a 350 Hz tone (seven samples per cycle, so every frame is identical)."""
    return struct.pack("<160h", *[int(amplitude * math.sin(2 * math.pi * 350 * i / 8000.0)) for i in range(160)])


class _Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def monotonic(self) -> float:
        return self.now


def _isolated(
    monkeypatch: pytest.MonkeyPatch, policy: tuple[bool, int] | None = None
) -> tuple[sip_ua.SipRtpProtocol, _Clock, list[bytes], list[str]]:
    """A media protocol without a socket and with a controllable clock: frames go straight into the VAD."""
    clock = _Clock()
    monkeypatch.setattr(sip_ua, "time", SimpleNamespace(monotonic=clock.monotonic))
    heard: list[str] = []
    stub = SimpleNamespace(
        name="stub",
        media_transport="rtp",
        state=SimpleNamespace(active_media_streams={}, configs={}),
        call_executor=SimpleNamespace(
            append_uplink_pcm=lambda call_uuid, pcm: None,
            note_customer_speech=lambda call_uuid: heard.append(call_uuid),
        ),
        dialog=None,
    )
    if policy is not None:  # what the script says about cutting the line that is playing: (allowed, progress needed %)
        stub.call_executor.interrupt_policy = lambda call_uuid: policy
    stub.dialog = SimpleNamespace(codec="pcmu", answered=True, ending=False, call_uuid="c1", remote_rtp=None, early_remote_rtp=None, rtp_peer_learned=False)
    proto = sip_ua.SipRtpProtocol(stub)
    proto.reset_for_call()
    proto._opening_pending = False
    proto._answered_at = clock.now
    turns: list[bytes] = []
    monkeypatch.setattr(proto, "_start_turn", lambda call_uuid, pcm, pre_line=False: turns.append(bytes(pcm)))
    return proto, clock, turns, heard


def _feed(proto: sip_ua.SipRtpProtocol, clock: _Clock, frames: list[bytes]) -> None:
    for pcm in frames:
        clock.now += 0.02
        proto._ingest_vad("c1", pcm)


def _our_line(proto: sip_ua.SipRtpProtocol, clock: _Clock, *, played_ms: float = 0.0, seconds: float = 5.0) -> int:
    """Our line is on the air: a full queue, started `played_ms` ago. Returns the number of queued frames."""
    proto._pending_frames = [b"\xff" * 160] * int(seconds / 0.02)
    proto._speech_started_at = clock.now - played_ms / 1000.0
    return len(proto._pending_frames)


def _drain(proto: sip_ua.SipRtpProtocol, clock: _Clock, turns: list[bytes], limit: int = 60) -> None:
    """Feed silence until the open turn is handed to ASR."""
    for _ in range(limit):
        if turns:
            return
        _feed(proto, clock, [SILENCE])
    raise AssertionError("the turn never reached ASR")


def _real_turns(monkeypatch: pytest.MonkeyPatch, proto: sip_ua.SipRtpProtocol, *, asr, on_call=None, reply=None) -> list:
    """Let the isolated protocol run its real turn handling against a fake recogniser and engine. Returns what the
    engine was asked (the recognised text and whether our line was on the air when it was asked). `on_call` runs
    before each engine call, with the number of calls made so far."""
    monkeypatch.setattr(proto, "_start_turn", sip_ua.SipRtpProtocol._start_turn.__get__(proto))
    monkeypatch.setattr(sip_ua, "transcribe_pcm16", asr)
    proto.ua.http_client_getter = None
    seen: list = []

    def control(call_uuid, action, text, **kwargs):
        if on_call is not None:
            on_call(len(seen))
        seen.append((text, kwargs.get("ai_speaking")))
        return {"ok": True, "engineResult": {}} if reply is None else reply(call_uuid)

    proto.ua.call_executor.control_call = control
    return seen


# ==================== barge-in gate ====================

async def test_a_loud_voice_never_cuts_the_first_650ms_of_our_line(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch)
    queued = _our_line(proto, clock)

    # Speech that starts inside the grace period and is over before the grace ends is echo, not an interruption
    _feed(proto, clock, [SILENCE] * 5 + [_tone(LOUD)] * 10 + [SILENCE] * 22)
    assert len(proto._pending_frames) == queued and turns == [] and heard == []

    # After the grace a 100 ms shout is still too short to cut the line
    _feed(proto, clock, [_tone(LOUD)] * 5 + [SILENCE] * 10)
    assert len(proto._pending_frames) == queued and turns == [] and heard == []

    # 160 ms of loud voice does interrupt: the queue is dropped and that voice opens the caller's turn
    _feed(proto, clock, [_tone(LOUD)] * 8)
    assert proto._pending_frames == [] and proto._turn_open is True and heard == ["c1"]
    assert bytes(proto._vad_buf) == _tone(LOUD) * 8  # nothing of the interrupting words is lost

    # The turn ends after 800 ms of trailing silence and reaches ASR whole
    _feed(proto, clock, [_tone(LOUD)] * 10 + [SILENCE] * 39)
    assert turns == []
    _feed(proto, clock, [SILENCE])
    assert turns == [_tone(LOUD) * 18 + SILENCE * 40] and not proto._turn_open


async def test_a_weak_voice_has_to_last_420ms_to_interrupt(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, _heard = _isolated(monkeypatch)
    assert 420 <= pcm16_rms(_tone(WEAK)) < 840
    queued = _our_line(proto, clock, played_ms=1000)

    _feed(proto, clock, [_tone(WEAK)] * 15 + [SILENCE] * 5)  # 300 ms, then a pause: line noise or a cough
    assert len(proto._pending_frames) == queued and turns == []
    _feed(proto, clock, [_tone(WEAK)] * 20 + [SILENCE] * 5)  # 400 ms on its own is not enough either
    assert len(proto._pending_frames) == queued and turns == []
    _feed(proto, clock, [_tone(WEAK)] * 21)  # 420 ms is
    assert proto._pending_frames == [] and proto._turn_open is True


async def test_our_echo_tail_does_not_open_a_turn_but_a_real_voice_does(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch)
    proto._speech_sent_at = clock.now  # the last packet of our line has just left

    _feed(proto, clock, [_tone(LOUD)] * 6 + [SILENCE] * 5)  # 120 ms: the echo of our own last words
    assert turns == [] and not proto._turn_open and heard == []

    _feed(proto, clock, [_tone(LOUD)] * 8)  # a sustained voice in that window is real
    assert proto._turn_open is True and heard == ["c1"] and bytes(proto._vad_buf) == _tone(LOUD) * 8
    _drain(proto, clock, turns)
    assert turns == [_tone(LOUD) * 8 + SILENCE * 40]


# ==================== the script's interrupt policy ====================

async def test_a_line_the_script_locks_plays_on_while_the_customer_is_still_heard(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch, policy=(False, 30))
    queued = _our_line(proto, clock, played_ms=2000)
    _feed(proto, clock, [_tone(LOUD)] * 8)  # a clear interruption two seconds into the line...
    assert len(proto._pending_frames) == queued  # ...does not cut it: the node may not be interrupted
    assert proto._turn_open is True and heard == ["c1"]  # ...but the words still open a turn
    _feed(proto, clock, [_tone(LOUD)] * 4 + [SILENCE] * 39)
    assert turns == [] and len(proto._pending_frames) == queued
    _feed(proto, clock, [SILENCE])  # the turn ends while the line is still playing: the engine decides on it
    assert turns == [_tone(LOUD) * 12 + SILENCE * 40] and len(proto._pending_frames) == queued


async def test_an_interruption_before_the_threshold_does_not_cut_the_line(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(True, 50))
    queued = _our_line(proto, clock, played_ms=2000, seconds=10.0)
    proto._playback = {"start": clock.now - 2.0, "dur": 10.0}  # 20% of the line has played
    _feed(proto, clock, [_tone(LOUD)] * 10)
    assert len(proto._pending_frames) == queued and proto._turn_open is True


async def test_an_interruption_from_the_threshold_on_cuts_the_line_at_once(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(True, 30))
    _our_line(proto, clock, played_ms=4000, seconds=10.0)
    proto._playback = {"start": clock.now - 4.0, "dur": 10.0}  # 40% played
    _feed(proto, clock, [_tone(LOUD)] * 8)
    assert proto._pending_frames == [] and proto._turn_open is True


async def test_a_customer_already_talking_when_our_line_starts_is_not_treated_as_an_interruption(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(False, 30))
    _feed(proto, clock, [_tone(LOUD)] * 10)  # the customer is mid-sentence on a quiet line...
    assert proto._turn_open is True and not proto._pending_frames
    proto.transport = SimpleNamespace(sendto=lambda data, addr: None, abort=lambda: None)
    try:
        proto.send_pcm(b"\x00\x01" * 3200)  # ...and our next line starts anyway
        started: list[bool] = []
        monkeypatch.setattr(proto, "_start_turn", lambda call_uuid, pcm, pre_line=False: started.append(pre_line))
        _feed(proto, clock, [_tone(LOUD)] * 5 + [SILENCE] * 40)
        # The rest of their turn is handed over whole, marked as older than the line, so the engine answers it rather
        # than refusing it as an interruption of a node that may not be interrupted
        assert started == [True] and proto._pending_frames  # and nothing was cut behind the engine's back
    finally:
        await proto.stop()


class _Recognizer:
    """A fake recogniser: the first turn takes as long as the test holds it, every later one answers at once."""

    def __init__(self) -> None:
        self.release = asyncio.Event()
        self.held = True

    async def __call__(self, pcm: bytes, cfg: dict, http_client=None) -> str:
        if self.held:
            self.held = False
            await self.release.wait()  # recognising the first turn takes a while
        return "今天天气不错啊"


async def test_words_queued_behind_a_turn_in_progress_do_not_cut_a_line_the_script_locks(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(False, 30))
    asr = _Recognizer()
    seen = _real_turns(monkeypatch, proto, asr=asr)
    queued = _our_line(proto, clock, played_ms=2000)
    proto._playback = {"start": clock.now - 2.0, "dur": 20.0}

    _feed(proto, clock, [_tone(LOUD)] * 8 + [SILENCE] * 40)  # a first try two seconds into the locked line
    await asyncio.sleep(0)
    first = proto._turn_task
    assert first is not None and not first.done() and len(proto._pending_frames) == queued

    _feed(proto, clock, [_tone(LOUD)] * 8 + [SILENCE] * 40)  # a second try while the first is still recognised
    assert proto._queued_utterance and seen == [] and len(proto._pending_frames) == queued

    asr.release.set()
    await first
    await proto._turn_task
    # Both tries reach the engine as what they are, attempts to cut the line that is still playing. The queued one
    # used to be handed over as older than the line, which cut a locked line behind the engine's back
    assert seen == [("今天天气不错啊", True), ("今天天气不错啊", True)]
    assert len(proto._pending_frames) == queued


async def test_words_said_before_a_new_line_begins_still_answer_at_once(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(False, 30))
    asr = _Recognizer()

    def our_answer(calls_so_far: int) -> None:
        if calls_so_far == 0:  # the engine has understood the first part, and our answer goes on the air
            _our_line(proto, clock)
            proto._playback = {"start": clock.now, "dur": 5.0}

    seen = _real_turns(monkeypatch, proto, asr=asr, on_call=our_answer)

    _feed(proto, clock, [_tone(LOUD)] * 10 + [SILENCE] * 40)  # a question on a quiet line
    await asyncio.sleep(0)
    _feed(proto, clock, [_tone(LOUD)] * 10 + [SILENCE] * 40)  # the rest of it, said while the first part is recognised
    assert proto._queued_utterance and seen == []

    asr.release.set()
    first = proto._turn_task
    await first
    await proto._turn_task
    # Their second part was over before our line began, so it is no interruption: the line yields to the answer
    assert [on_air for _text, on_air in seen] == [False, False] and proto._pending_frames == []


async def test_a_human_agents_line_is_never_cut_by_a_customer_who_was_already_talking(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch, policy=(False, 30))

    async def asr(pcm, cfg, http_client=None):
        return "今天天气不错啊"

    seen = _real_turns(monkeypatch, proto, asr=asr, reply=lambda call_uuid: {"ok": True, "mutedByHandover": True})
    _feed(proto, clock, [_tone(LOUD)] * 10)  # the customer is mid-sentence...
    assert proto._turn_open
    proto.transport = SimpleNamespace(sendto=lambda data, addr: None, abort=lambda: None)
    monkeypatch.setattr(proto, "_ensure_sender", lambda: None)  # the frames stay queued: the bookkeeping is under test
    proto.mute()  # ...when a human agent takes the call over and starts to speak
    proto.send_pcm(_tone(LOUD) * 100, force=True)

    _feed(proto, clock, [_tone(LOUD)] * 5 + [SILENCE] * 40)  # the customer finishes their sentence
    await proto._turn_task
    # What is on the air is the agent's speech: the customer's words are still written down, but it is never cut
    assert len(proto._pending_frames) == 100 and seen == [("今天天气不错啊", True)]


async def test_audio_queued_behind_a_playing_line_keeps_the_playback_window_open(monkeypatch: pytest.MonkeyPatch):
    proto, clock, _turns, _heard = _isolated(monkeypatch)
    proto.transport = SimpleNamespace(sendto=lambda data, addr: None, abort=lambda: None)
    monkeypatch.setattr(proto, "_ensure_sender", lambda: None)  # nothing leaves: only the bookkeeping is under test
    one_second = b"\x00\x01" * PCM_RATE  # 16-bit mono samples

    proto.send_pcm(one_second)
    clock.now += 0.4
    proto.send_pcm(one_second * 2)  # two more seconds queued behind it
    clock.now += 1.1
    playing, pct = proto._playback_status()
    # A third into the three seconds on the air. The window used to cover only the first second, so the rest of the
    # line played on while reporting itself as finished and over
    assert playing is True and 30 <= pct <= 40
    assert proto._predates_line(clock.now) is False  # nothing began before this line did
    assert proto._predates_line(clock.now - 2.0) is True  # a turn that did is no interruption of it


# ==================== opening gate ====================

async def test_nothing_becomes_a_turn_before_the_greeting_is_on_the_line(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch)
    proto._opening_pending = True  # what reset_for_call leaves: the greeting has not started yet

    # The click of answering and early-media noise used to be heard as "嗯" and trigger a node ahead of the greeting
    _feed(proto, clock, [_tone(LOUD)] * 30 + [SILENCE] * 30)
    assert turns == [] and heard == [] and not proto._turn_open and not proto._vad_buf

    proto._opening_pending = False  # what the sender does when the greeting's first frame goes out
    _feed(proto, clock, [_tone(LOUD)] * 30 + [SILENCE] * 40)
    assert len(turns) == 1 and heard == ["c1"] and len(turns[0]) == 70 * 320


async def test_the_opening_gate_opens_by_itself_when_no_greeting_ever_plays(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, _heard = _isolated(monkeypatch)
    proto._opening_pending = True
    proto._answered_at = clock.now - sip_ua.OPENING_GATE_MAX_SEC - 1.0
    _feed(proto, clock, [_tone(LOUD)] * 30 + [SILENCE] * 40)
    assert len(turns) == 1


# ==================== voice onset and the threshold ====================

async def test_a_click_or_a_short_blip_never_becomes_a_turn(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch)
    _feed(proto, clock, [_tone(LOUD)] + [SILENCE] * 20)  # one loud frame
    _feed(proto, clock, [_tone(LOUD)] * 5 + [SILENCE] * 20)  # 100 ms: under the 120 ms onset threshold
    assert turns == [] and heard == [] and not proto._vad_buf and not proto._onset_buf

    # Two short bursts inside one 300 ms window add up to the 120 ms that open a turn
    _feed(proto, clock, [_tone(LOUD)] * 4 + [SILENCE] * 6 + [_tone(LOUD)] * 4)
    assert proto._turn_open is True and heard == ["c1"] and bytes(proto._vad_buf) == _tone(LOUD) * 8
    _feed(proto, clock, [_tone(LOUD)] * 6 + [SILENCE] * 40)
    assert turns == [_tone(LOUD) * 14 + SILENCE * 40]


async def test_the_voice_threshold_rises_with_the_noise_on_the_line(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, _heard = _isolated(monkeypatch)
    hum = _tone(WEAK)
    assert pcm16_rms(hum) >= 420  # a hum that would count as speech on a quiet line
    _feed(proto, clock, [hum] * sip_ua.VAD_WARMUP_FRAMES)  # the first 1.2 s seed the noise floor
    assert 1200 <= proto._vad_threshold <= 1400  # noise * 2.5 + 150

    # Once seeded the hum is background: it closes the turn the warm-up opened and never opens another
    _feed(proto, clock, [hum] * 120)
    assert len(turns) == 1 and not proto._turn_open
    # ...while a real voice still gets through
    _feed(proto, clock, [_tone(LOUD)] * 10 + [SILENCE] * 40)
    assert len(turns) == 2 and pcm16_rms(turns[1][: 10 * 320]) > 2000  # the voice, without its trailing silence

    # A quiet line keeps the threshold at the configured floor
    proto, clock, turns, _heard = _isolated(monkeypatch)
    _feed(proto, clock, [SILENCE] * sip_ua.VAD_WARMUP_FRAMES)
    assert proto._vad_threshold == 420
    _feed(proto, clock, [_tone(WEAK)] * 10 + [SILENCE] * 40)
    assert len(turns) == 1


async def test_a_turn_that_never_ends_is_cut_at_20_seconds(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, _heard = _isolated(monkeypatch)
    _feed(proto, clock, [_tone(LOUD)] * (int(sip_ua.VAD_MAX_TURN_SEC / 0.02) - 1))
    assert turns == []
    _feed(proto, clock, [_tone(LOUD)])
    assert len(turns) == 1 and len(turns[0]) == int(sip_ua.VAD_MAX_TURN_SEC * PCM_RATE * 2)


# ==================== on a real dialog ====================

@pytest.fixture
async def env(monkeypatch: pytest.MonkeyPatch, tmp_path: Path):
    harness = Harness(monkeypatch, tmp_path)
    try:
        yield harness
    finally:
        await harness.close()


async def test_our_stream_never_stops_once_the_call_is_answered(env: Harness):
    srv = await env.server()
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)

    # Nothing is being said, yet a silence frame still leaves every 20 ms: the peer's NAT binding and jitter
    # buffer see one continuous stream, as they do with aisip
    assert agent.rtp is not None
    sent = agent.rtp.stats["outPackets"]
    await asyncio.sleep(1.0)
    assert agent.rtp.stats["outPackets"] - sent >= 40
    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=3, what="BYE")


async def test_the_farewell_plays_to_the_end_and_the_bye_follows_a_short_pause(env: Harness, monkeypatch: pytest.MonkeyPatch):
    farewell = b"\x00\x02" * (7 * PCM_RATE)  # 7 s, longer than the fixed wait that used to cut it
    opening = b"\x00\x01" * 1600  # 0.2 s, ten frames

    async def _synth(text, cfg, **kwargs):
        return farewell if "再见" in text else opening

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _synth)
    srv = await env.server()
    srv.silence_after_answer = 40.0  # a live line: without inbound RTP the 6 s media watchdog would end the call first
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)
    env.asr_text = "不需要"  # -> the refusal branch -> the farewell node
    farewell_at: list[float] = []
    notify = env.executor._notify

    async def _timed_notify(evt: dict) -> None:
        if evt["type"] == "call.turn" and evt.get("nodeName") == "礼貌挂断":
            farewell_at.append(time.monotonic())
        await notify(evt)

    env.executor._notify = _timed_notify

    # The reply already starts while the server is still sending the tail of its silence, so time it at the event
    await srv.stream_speech()
    assert len(farewell_at) == 1
    codec = agent.dialog.codec
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=16, what="BYE after the farewell")
    # 7 s of audio, then the 1.5 s window for a last word
    assert time.monotonic() - farewell_at[0] >= 7.0 + sip_ua.END_GRACE_SECONDS - 0.2
    quiet = bytes([0xFF if codec == "pcmu" else 0xD5]) * 160
    spoken = [payload for _data, _pt, _ts, _seq, _marker, payload in srv.rtp.rtp if payload != quiet]
    assert len(spoken) == 360  # the ten opening frames and all 350 farewell frames reached the line before the BYE
    assert len(env.ended_events()) == 1 and agent.dialog is None


async def test_the_silence_guard_ends_the_call_with_a_bye(env: Harness):
    env.state.configs["guards"] = {"silencePromptSeconds": 0.3, "silenceHangupSeconds": 0.9, "silenceRetries": 1}
    srv = await env.server()
    srv.silence_after_answer = 20.0  # a live line where nobody says a word
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)

    # The guards reach the line through the hooks the media path registered when the call was answered
    hooks = env.executor._calls[call_uuid].media
    assert callable(hooks["hangup"]) and hooks["busy"].__self__ is agent.rtp and hooks["speak"].__self__ is agent.rtp
    assert hooks["busy"]() is False  # nobody is speaking and no turn is in flight

    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=12, what="BYE from the silence guard")
    ended = env.ended_events()
    assert len(ended) == 1 and "客户静默" in ended[0]["endReason"]
    last_line = [e for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"][-1]
    assert last_line["text"] == "那就不打扰您了，祝您生活愉快，再见。"
    assert agent.dialog is None and not env.executor.has_call(call_uuid)


# ==================== robustness fixes from the cross review ====================

async def test_each_call_gets_a_new_ssrc_so_the_reset_clock_does_not_look_like_a_stale_stream(monkeypatch: pytest.MonkeyPatch):
    proto, _clock, _turns, _heard = _isolated(monkeypatch)
    first = proto.ssrc
    proto.reset_for_call()
    assert proto.ssrc != first and proto._rtp_clock == 0


async def test_inbound_packets_that_are_not_20ms_are_cut_into_20ms_frames(monkeypatch: pytest.MonkeyPatch):
    loop = asyncio.get_running_loop()
    peer = PacketSink()
    await loop.create_datagram_endpoint(lambda: peer, local_addr=("127.0.0.1", 0))
    proto, _clock, _turns, _heard = _isolated(monkeypatch)
    transport, _ = await loop.create_datagram_endpoint(lambda: proto, local_addr=("127.0.0.1", 0))
    proto_addr = transport.get_extra_info("sockname")
    proto.ua.dialog.remote_rtp = peer.addr
    proto.ua.dialog.rtp_peer_learned = True
    fed: list[int] = []
    monkeypatch.setattr(proto, "_ingest_vad", lambda call_uuid, pcm: fed.append(len(pcm)))

    def _packet(pcm: bytes, seq: int) -> bytes:
        return struct.pack("!BBHII", 0x80, 0x00, seq, 160 * seq, 7) + pcmu_encode(pcm)

    try:
        peer.transport.sendto(_packet(_tone(LOUD) * 2, 1), proto_addr)  # 40 ms -> 2 frames
        peer.transport.sendto(_packet(_tone(LOUD) * 3, 2), proto_addr)  # 60 ms -> 3 frames
        peer.transport.sendto(_packet(bytes(240 * 2), 3), proto_addr)  # 30 ms -> 1 frame, 10 ms held back
        peer.transport.sendto(_packet(bytes(240 * 2), 4), proto_addr)  # another 30 ms: with the part held back, 2 frames
        await wait_until(lambda: len(fed) >= 8, timeout=3, what="20 ms frames")
        await asyncio.sleep(0.1)
        assert fed == [320] * 8  # every frame handed to the VAD is exactly 20 ms, whatever the packet size
    finally:
        await proto.stop()
        peer.transport.abort()  # type: ignore[union-attr]


async def test_a_human_agents_line_is_not_cut_by_the_customers_voice(monkeypatch: pytest.MonkeyPatch):
    proto, clock, turns, heard = _isolated(monkeypatch)
    proto._muted = True  # a human agent holds the line and is speaking through it
    _our_line(proto, clock, played_ms=2000)
    _feed(proto, clock, [_tone(LOUD)] * 12)
    assert proto._pending_frames  # nothing was flushed
    assert proto._turn_open is True and heard == ["c1"]  # ...but the customer's words are still collected


async def test_queued_frames_that_can_never_be_sent_do_not_hold_the_call():
    stub = SimpleNamespace(
        name="stub",
        media_transport="rtp",
        state=SimpleNamespace(active_media_streams={}, configs={}),
        call_executor=SimpleNamespace(append_uplink_pcm=lambda a, b: None, note_customer_speech=lambda a: None),
        dialog=None,
    )
    stub.dialog = SimpleNamespace(codec="pcmu", answered=True, ending=False, call_uuid="c1", remote_rtp=None, early_remote_rtp=None, rtp_peer_learned=False)
    proto = sip_ua.SipRtpProtocol(stub)  # the real clock here: the stall timer is what is under test
    proto.reset_for_call()
    proto._pending_frames = [b"\xff" * 160] * 50  # queued, but there is no transport and no remote address
    started = time.monotonic()
    await asyncio.wait_for(proto.wait_drained(60.0), 6)
    assert time.monotonic() - started < 4 and proto._pending_frames == []


# ==================== the script's interrupt policy, on a real dialog ====================

def _spoken_frames(srv, codec: str) -> list[bytes]:
    quiet = bytes([0xFF if codec == "pcmu" else 0xD5]) * 160
    return [payload for _data, _pt, _ts, _seq, _marker, payload in srv.rtp.rtp if payload != quiet]


async def test_a_line_that_may_not_be_interrupted_plays_to_the_end_and_the_customer_is_heard_afterwards(
    env: Harness, monkeypatch: pytest.MonkeyPatch
):
    long_line = b"\x00\x02" * (5 * PCM_RATE)  # 5 s
    short = b"\x00\x01" * 1600  # 0.2 s, ten frames

    async def _synth(text, cfg, **kwargs):
        return long_line if "微信" in text else short  # node 2's question is the long one

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _synth)
    srv = await env.server()
    srv.silence_after_answer = 40.0
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)
    env.asr_text = "是的，高三"
    await srv.stream_speech()
    await wait_until(
        lambda: any(e["type"] == "call.turn" and e.get("role") == "ai" and e.get("nodeName") == "微信邀约" for e in env.events),
        timeout=6, what="the question that may not be interrupted",
    )
    await asyncio.sleep(0.75)  # past the grace period, with most of the 5 s question still to go
    env.asr_text = "可以"  # the agreeing answer, said over a question the script does not let the customer cut
    await srv.stream_speech()
    await wait_until(
        lambda: any(e["type"] == "call.turn" and e.get("role") == "customer" and e["text"] == "可以" for e in env.events),
        timeout=6, what="the customer being heard over the line",
    )
    await asyncio.sleep(0.3)
    # The words were recognised but the node may not be interrupted: no answer, no hang-up, the question plays on
    assert env.ended_events() == []
    assert [e["nodeName"] for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"] == ["开场白", "微信邀约"]
    await wait_playback_idle(agent)
    assert agent.dialog is not None
    assert len(_spoken_frames(srv, agent.dialog.codec)) == 260  # the ten opening frames and all 250 of the question

    # Once the question is over, the same words are an ordinary turn: they take the agreeing branch and end the call
    await srv.stream_speech()
    await wait_until(lambda: env.ended_events(), timeout=8, what="the agreeing branch ends the call")


async def test_an_answer_before_the_interrupt_threshold_is_held_until_the_threshold_and_then_answered(
    env: Harness, monkeypatch: pytest.MonkeyPatch
):
    opening = b"\x00\x01" * (6 * PCM_RATE)  # a 6 s greeting
    short = b"\x00\x02" * 1600  # 0.2 s, ten frames

    async def _synth(text, cfg, **kwargs):
        return opening if "高三吗" in text else short  # only the greeting's question is the long one

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _synth)
    srv = await env.server()
    srv.silence_after_answer = 40.0
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_until(lambda: any(e["type"] == "call.turn" and e.get("role") == "ai" for e in env.events), timeout=4, what="greeting")
    await asyncio.sleep(0.75)
    env.asr_text = "是的，高三"  # the answer to the greeting's question, given long before the greeting has finished
    await srv.stream_speech()
    # The opening node may be interrupted from 30%: the greeting is not cut the moment the customer starts (about
    # 1 s in, which would be some 45 frames), only once their answer is in and the line is past 30% (2 s in or later:
    # the fake stream runs slower than nominal on Windows' coarse timer)
    await wait_until(
        lambda: any(e["type"] == "call.turn" and e.get("role") == "ai" and e.get("nodeName") == "微信邀约" for e in env.events),
        timeout=8, what="the early answer being accepted",
    )
    await asyncio.sleep(0.5)
    assert agent.dialog is not None
    greeting_frames = len(_spoken_frames(srv, agent.dialog.codec)) - 10  # the ten frames of the answer follow the cut
    assert 95 <= greeting_frames <= 170
    customer = next(e for e in env.events if e["type"] == "call.turn" and e.get("role") == "customer")
    assert customer["text"] == "是的，高三"
    await agent.hangup(call_uuid)
