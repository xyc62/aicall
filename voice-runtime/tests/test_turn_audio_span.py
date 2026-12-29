"""Per-turn audio spans: every AI / customer / agent line is located in the stereo recording by milliseconds."""
from __future__ import annotations

import asyncio
import sys
import wave
from pathlib import Path

import numpy as np
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from app.call_executor import LiveCallExecutor
from app.dialogue_engine import DialogueEngine
from app.media_gateway import CallAudioRecorder
from app.media_engines import PCM_RATE
from app.state import RuntimeState
from test_anti_jump_engine import _sample_compiled_graph

FRAMES_PER_MS = PCM_RATE // 1000  # 8 stereo frames per millisecond


def _tone_pcm(ms: int, seed: int) -> bytes:
    """`ms` of 8 kHz s16le mono audio that is never silent."""
    n = ms * 8
    return ((np.random.default_rng(seed).integers(3000, 12000, n)) * ((-1) ** np.arange(n))).astype("<i2").tobytes()


def _read_stereo(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        assert wf.getnchannels() == 2
        assert wf.getsampwidth() == 2
        assert wf.getframerate() == PCM_RATE
        return np.frombuffer(wf.readframes(wf.getnframes()), dtype="<i2").reshape(-1, 2)


def _assert_span_is(turns: list[tuple[str, int, int]], span, index: int) -> None:
    channel, start, end = turns[index]
    assert span == (start, end)
    assert end > start
    if index > 0:
        # turns never overlap, and the 180 ms pause keeps them apart
        assert start >= turns[index - 1][2] + 180


def test_append_mono_turn_returns_exact_non_overlapping_spans(tmp_path: Path) -> None:
    rec = CallAudioRecorder("span-rec-001", recordings_dir=tmp_path)
    assert rec.current_ms() == 0

    cust1, ai1, cust2, ai2 = _tone_pcm(100, 1), _tone_pcm(240, 2), _tone_pcm(1005, 3), _tone_pcm(60, 4)
    turns = [("customer", 0, 100), ("ai", 280, 520), ("customer", 700, 1705), ("ai", 1885, 1945)]

    for i, (channel, pcm) in enumerate([("customer", cust1), ("ai", ai1), ("customer", cust2), ("ai", ai2)]):
        span = rec.append_mono_turn(channel, pcm)
        _assert_span_is(turns, span, i)
        assert rec.current_ms() == turns[i][2] + 180

    # nothing to write -> nothing reported
    assert rec.append_mono_turn("ai", b"") is None
    assert rec.append_mono_turn("ai", b"\x01") is None  # half a sample
    assert rec.append_mono_turn("ai", b"") is None

    audio_path = rec.finalize()
    local_path = tmp_path / "span-rec-001.wav"
    assert local_path.is_file()
    audio = _read_stereo(local_path)
    assert audio_path.endswith("span-rec-001.wav")
    total_ms = len(audio) // FRAMES_PER_MS
    assert total_ms == turns[-1][2] + 180

    # The millisecond range of each turn reproduces exactly that turn's audio, on its own channel only
    marked = np.zeros(len(audio), dtype=bool)
    for (channel, start, end), pcm in zip(turns, [cust1, ai1, cust2, ai2]):
        seg = audio[start * FRAMES_PER_MS : end * FRAMES_PER_MS]
        assert seg[:, 0 if channel == "customer" else 1].tobytes() == pcm
        assert not seg[:, 1 if channel == "customer" else 0].any()
        marked[start * FRAMES_PER_MS : end * FRAMES_PER_MS] = True
    # everything outside the marked ranges (the pauses) is silence on both channels
    assert not audio[~marked].any()

    # finalized recorder refuses further writes
    assert rec.append_mono_turn("ai", ai1) is None


def test_current_ms_follows_stream_writes(tmp_path: Path) -> None:
    rec = CallAudioRecorder("span-rec-002", recordings_dir=tmp_path)
    rec.append_mono_stream("customer", _tone_pcm(250, 7))
    assert rec.current_ms() == 250
    assert rec.append_mono_turn("ai", _tone_pcm(120, 8)) == (250, 370)
    assert rec.current_ms() == 550


@pytest.mark.asyncio
async def test_simulated_call_turns_carry_audio_spans() -> None:
    state = RuntimeState()
    events: list[dict] = []

    async def fake_notify(evt: dict) -> None:
        events.append(evt)

    executor = LiveCallExecutor(state, DialogueEngine(), fake_notify)
    bg: set[asyncio.Task] = set()

    def spawn(coro):
        t = asyncio.create_task(coro)
        bg.add(t)
        t.add_done_callback(bg.discard)
        return t

    res = executor.start_call(
        call_uuid="call-span-001",
        tenant_id="1",
        script_id="101",
        graph=_sample_compiled_graph(),
        phone="13800138111",
        customer_name="张先生",
        auto_customer=False,
        spawn_fn=spawn,
    )
    assert res["accepted"] is True
    await asyncio.sleep(0.7)

    def _turns(kind: str | None = None) -> list[dict]:
        return [e for e in events if e["type"] == "call.turn" and (kind is None or e["role"] == kind)]

    def _check_spans(ts: list[dict]) -> None:
        assert ts
        for e in ts:
            assert isinstance(e.get("audioStartMs"), int), e
            assert isinstance(e.get("audioEndMs"), int), e
            assert e["audioEndMs"] > e["audioStartMs"]
            assert e["audioStartMs"] >= 0
        for prev, cur in zip(ts, ts[1:]):
            assert cur["audioStartMs"] >= prev["audioEndMs"]

    # Opening lines: each one located in the recording, in order
    opening = list(_turns())
    assert opening and all(e["role"] == "ai" for e in opening)
    _check_spans(opening)

    # Customer turn (simulated by TTS on the customer track), then the AI reply
    r = await executor.control_call("call-span-001", "customer_say", "你们学费多少钱")
    assert r["ok"] is True
    rest = _turns()[len(opening):]
    assert rest[0]["role"] == "customer" and rest[0]["text"] == "你们学费多少钱"
    assert rest[1]["role"] == "ai"
    _check_spans(rest)
    assert rest[0]["audioStartMs"] >= opening[-1]["audioEndMs"]

    # The spans are offsets into the call's own recording
    session = executor._calls["call-span-001"]
    recorder_ms = session.recorder.current_ms()
    assert all(e["audioEndMs"] <= recorder_ms for e in _turns())

    await executor.control_call("call-span-001", "hangup")
    await asyncio.sleep(0)
    assert not bg


@pytest.mark.asyncio
async def test_customer_span_consumes_uplink_offsets_and_resets() -> None:
    events: list[dict] = []

    async def fake_notify(evt: dict) -> None:
        events.append(evt)

    executor = LiveCallExecutor(RuntimeState(), DialogueEngine(), fake_notify)

    def spawn(coro):
        return asyncio.create_task(coro)

    executor.start_call(
        call_uuid="call-span-002",
        tenant_id="1",
        script_id="101",
        graph=_sample_compiled_graph(),
        phone="13800138222",
        customer_name="李女士",
        auto_customer=False,
        spawn_fn=spawn,
    )
    await asyncio.sleep(0.7)
    session = executor._calls["call-span-002"]
    opening_end = [e for e in events if e["type"] == "call.turn"][-1]["audioEndMs"]

    executor.append_uplink_pcm("call-span-002", _tone_pcm(300, 11))
    executor.append_uplink_pcm("call-span-002", _tone_pcm(200, 12))
    assert session.customer_turn_start_ms == opening_end + 180
    assert session.customer_turn_end_ms == opening_end + 180 + 500

    r = await executor.control_call("call-span-002", "customer_say", "你们学费多少钱", record_customer_tts=False)
    assert r["ok"] is True
    assert session.customer_turn_start_ms is None and session.customer_turn_end_ms is None

    cust = [e for e in events if e["type"] == "call.turn" and e["role"] == "customer"][-1]
    assert (cust["audioStartMs"], cust["audioEndMs"]) == (opening_end + 180, opening_end + 680)

    # A turn heard with no uplink audio of its own carries no span
    before = len(events)
    r = await executor.control_call("call-span-002", "customer_say", "你们学费多少钱", record_customer_tts=False)
    assert r["ok"] is True
    cust = [e for e in events[before:] if e["type"] == "call.turn" and e["role"] == "customer"]
    assert len(cust) == 1
    assert "audioStartMs" not in cust[0] and "audioEndMs" not in cust[0]

    if "call-span-002" in executor._calls:
        await executor.control_call("call-span-002", "hangup")
