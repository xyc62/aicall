"""Call guards on real lines (aisip parity): silence prompts, the forced hang-up, the max-call length and the
speech fallback chain that keeps a line audible when no engine is configured."""
from __future__ import annotations

import asyncio
import copy
import math
import struct
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import app.call_executor as call_executor_module
import app.media_gateway as media_gateway
from app.call_executor import GUARD_DEFAULTS, LiveCallExecutor
from app.dialogue_engine import DialogueEngine
from app.media_engines import PCM_RATE
from app.state import RuntimeState
from test_anti_jump_engine import _graph_with_a_jump_chain, _sample_compiled_graph
from test_preset_speech import _resampled, _speaking_items, _tone_pcm, _write_wav

OPENING = "您好，这边是新远通升学规划中心，请问孩子今年是高三吗？"
EXCEED = "那就不打扰您了，祝您生活愉快，再见。"
UNKNOWN_EXCEED = "我们安排专员稍后与您联系，祝您生活愉快，再见。"


def _tone(seconds: float) -> bytes:
    n = int(seconds * PCM_RATE)
    return struct.pack(f"<{n}h", *[int(6000 * math.sin(2 * math.pi * 440 * i / PCM_RATE)) for i in range(n)])


class Rig:
    """A real-media session on a line whose speak / hang-up / busy hooks are plain recorders."""

    def __init__(
        self,
        monkeypatch: pytest.MonkeyPatch,
        *,
        guards: dict | None = None,
        synth=None,
        settings: dict | None = None,
    ) -> None:
        self.events: list[dict] = []
        self.spoken: list[bytes] = []
        self.hangups: list[tuple[str, bool]] = []
        self.synthesized: list[str] = []
        self.busy = False
        self.bg: set[asyncio.Task] = set()

        async def _notify(evt: dict) -> None:
            self.events.append(dict(evt))

        async def _synth(text, cfg, **kwargs):
            self.synthesized.append(text)
            return _tone(0.2) if synth is None else await synth(text, cfg, **kwargs)

        monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _synth)
        self.state = RuntimeState()
        self.state.configs["tts"] = {"allowPlaceholderAudio": True}
        if guards is not None:
            self.state.configs["guards"] = dict(guards)
        self.executor = LiveCallExecutor(self.state, DialogueEngine(), _notify)
        self.graph = _sample_compiled_graph()
        if settings is not None:
            self.graph["settings"] = dict(settings)

    def _spawn(self, coro) -> asyncio.Task:
        task = asyncio.create_task(coro)
        self.bg.add(task)
        task.add_done_callback(self.bg.discard)
        return task

    def start(self, call_uuid: str = "call-guard-01") -> dict:
        return self.executor.start_call(
            call_uuid=call_uuid,
            tenant_id="1",
            script_id="101",
            graph=self.graph,
            phone="10086",
            customer_name="测试客户",
            auto_customer=False,
            real_media=True,
            spawn_fn=self._spawn,
        )

    async def answer(self, call_uuid: str = "call-guard-01") -> str:
        assert self.start(call_uuid)["accepted"] is True
        await asyncio.wait_for(self.executor.wait_opening_pcm(call_uuid, timeout=3.0), 6)
        assert await self.executor.mark_media_connected(
            call_uuid,
            speak=self.spoken.append,
            hangup=lambda reason, drain=False: self.hangups.append((reason, drain)),
            busy=lambda: self.busy,
        ) is True
        return call_uuid

    def ai_lines(self) -> list[str]:
        return [e["text"] for e in self.events if e["type"] == "call.turn" and e.get("role") == "ai"]

    def ended(self) -> list[dict]:
        return [e for e in self.events if e["type"] == "call.ended"]

    async def close(self) -> None:
        await asyncio.gather(*self.bg, return_exceptions=True)


def _guard_defaults_follow_aisip_and_take_overrides():
    assert GUARD_DEFAULTS == {
        "silencePromptSeconds": 12.0,
        "silenceHangupSeconds": 30.0,
        "silencePrompts": ["您好，在吗", "喂，在听吗"],
        "silenceRetries": 3,
        "silenceExceedText": EXCEED,
    }
    state = RuntimeState()
    executor = LiveCallExecutor(state, DialogueEngine(), None)
    assert executor._guard_cfg() == GUARD_DEFAULTS
    state.configs["guards"] = {"silencePromptSeconds": 5, "silencePrompts": ["在吗"]}
    cfg = executor._guard_cfg()
    assert cfg["silencePromptSeconds"] == 5 and cfg["silencePrompts"] == ["在吗"] and cfg["silenceHangupSeconds"] == 30.0


async def wait_for(pred, timeout: float) -> None:
    deadline = asyncio.get_running_loop().time() + timeout
    while not pred():
        assert asyncio.get_running_loop().time() < deadline, "timed out waiting for the guard"
        await asyncio.sleep(0.05)


async def test_silence_prompts_rotate_and_the_call_ends_once_they_are_used_up(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25, "silenceRetries": 2})
    call_uuid = await rig.answer()
    await wait_for(lambda: rig.ended(), 10)
    # The greeting, then the two prompts, then the farewell; each line was put on the line
    assert rig.ai_lines() == [OPENING, "您好，在吗", "喂，在听吗", EXCEED]
    assert len(rig.spoken) == 3 and all(rig.spoken)  # the prompts and the farewell; the greeting is the media path's
    assert len(rig.hangups) == 1 and rig.hangups[0][1] is True  # drain=True: the farewell plays out before the BYE
    assert "提醒 2 次无应答" in rig.hangups[0][0]
    assert len(rig.ended()) == 1 and rig.ended()[0]["endReason"] == rig.hangups[0][0]
    assert not rig.executor.has_call(call_uuid)
    # The heartbeat dies with the call: nothing else is ever said or reported
    before = len(rig.events)
    await asyncio.sleep(1.6)
    assert len(rig.events) == before and rig.hangups == rig.hangups[:1]
    await rig.close()


async def test_a_customer_who_never_speaks_is_hung_up_on_by_the_clock(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0, "silenceHangupSeconds": 0.5})
    call_uuid = await rig.answer()
    await wait_for(lambda: rig.ended(), 6)
    assert rig.ai_lines() == [OPENING, EXCEED]  # no prompts configured, only the farewell
    assert "客户静默" in rig.hangups[0][0] and rig.hangups[0][1] is True
    assert len(rig.ended()) == 1
    await rig.close()


async def test_customer_speech_restarts_the_prompt_chain(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.5})
    call_uuid = await rig.answer()
    session = rig.executor._calls[call_uuid]

    # Silence clocks restart whenever the customer is heard, so nobody talks over them
    for _ in range(6):
        await asyncio.sleep(0.25)
        rig.executor.note_customer_speech(call_uuid)
    assert rig.ai_lines() == [OPENING] and rig.ended() == []

    await wait_for(lambda: len(rig.ai_lines()) == 2, 4)  # the first prompt
    assert rig.ai_lines()[1] == "您好，在吗" and session.silence_prompt_count == 1
    rig.executor.note_customer_speech(call_uuid)
    assert session.silence_prompt_count == 0
    await wait_for(lambda: len(rig.ai_lines()) == 3, 4)
    assert rig.ai_lines()[2] == "您好，在吗"  # the chain started over from the first wording
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_the_script_max_call_length_ends_the_call(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, settings={"maxCallMin": 10})
    call_uuid = await rig.answer()
    assert rig.executor._calls[call_uuid].max_call_seconds == 600.0
    rig.executor._calls[call_uuid].max_call_seconds = 1.2  # the setting is in minutes; the clock is tested in seconds
    await wait_for(lambda: rig.ended(), 5)
    assert rig.ai_lines() == [OPENING]  # nothing is said on the way out
    assert "最长通话时长" in rig.hangups[0][0] and rig.hangups[0][1] is True
    assert rig.ended()[0]["endReason"].startswith("超过最长通话时长") and rig.ended()[0]["goodbyeDurationMs"] == 0
    await rig.close()


async def test_without_a_max_call_setting_the_call_has_no_length_limit(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch)
    assert rig.start()["accepted"] is True
    assert rig.executor._calls["call-guard-01"].max_call_seconds == 0.0
    await rig.executor.control_call("call-guard-01", "hangup")

    rig = Rig(monkeypatch, settings={"maxCallMin": "abc"})
    assert rig.start()["accepted"] is True
    assert rig.executor._calls["call-guard-01"].max_call_seconds == 0.0  # an unparsable value means "no limit"
    await rig.executor.control_call("call-guard-01", "hangup")

    # Simulation calls have no media: the guards leave them alone
    res = rig.executor.start_call(
        call_uuid="call-sim-01", tenant_id="1", script_id="101", graph={**rig.graph, "settings": {"maxCallMin": 10}},
        phone="10086", customer_name="测试客户", auto_customer=False, real_media=False, spawn_fn=rig._spawn,
    )
    assert res["accepted"] is True
    assert rig.executor._calls["call-sim-01"].max_call_seconds == 0.0
    await rig.executor.mark_media_connected("call-sim-01")
    assert rig.executor._calls["call-sim-01"].guard_task is None
    await rig.executor.control_call("call-sim-01", "hangup")
    await rig.close()


async def test_the_guards_stay_out_of_a_handed_over_call(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.2, "silenceHangupSeconds": 0.4})
    call_uuid = await rig.answer()
    await rig.executor.control_call(call_uuid, "handover")
    await asyncio.sleep(2.5)
    assert rig.ai_lines() == [OPENING] and rig.ended() == [] and rig.hangups == []

    await rig.executor.control_call(call_uuid, "resume_ai")  # back in the AI's hands: the clocks run again
    await wait_for(lambda: rig.ended(), 5)
    assert "客户静默" in rig.ended()[0]["endReason"]
    await rig.close()


async def test_no_prompt_is_played_over_a_customer_who_is_speaking(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.2})
    call_uuid = await rig.answer()
    rig.busy = True  # an utterance is being collected or processed
    await asyncio.sleep(2.5)
    assert rig.ai_lines() == [OPENING] and rig.ended() == []

    rig.busy = False
    await wait_for(lambda: len(rig.ai_lines()) == 2, 4)
    assert rig.ai_lines()[1] == "您好，在吗"
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


@pytest.fixture
def preset_dir(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    root = tmp_path / "script_audio"
    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", root)
    call_executor_module._PRESET_PCM_CACHE.clear()
    return root


async def test_without_a_speech_engine_the_silence_prompt_replays_what_the_customer_last_heard(
    preset_dir: Path, monkeypatch: pytest.MonkeyPatch
):
    graph = _sample_compiled_graph()
    tone = _tone_pcm(0.4)
    for key, _item in _speaking_items(graph):
        _write_wav(preset_dir / "s101" / f"{key}.wav", tone, 24000)

    async def _engine_down(text, cfg, **kwargs):
        raise RuntimeError("语音合成失败：TTS 引擎均不可用，已拒绝向真实通话播放占位音频")

    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25, "silenceRetries": 1}, synth=_engine_down)
    rig.state.configs["tts"] = {"qianwenApiKey": "configured-but-down"}
    call_uuid = await rig.answer()
    recorded = _resampled(tone)
    assert rig.synthesized == [] and rig.ai_lines() == [OPENING]  # the greeting comes from its recording

    # "您好，在吗" has no recording and nothing can synthesize it: the customer hears the greeting's question again
    await wait_for(lambda: rig.ai_lines()[-1] == "您好，在吗", 5)
    assert rig.spoken == [recorded] and rig.synthesized == ["您好，在吗"]
    session = rig.executor._calls[call_uuid]
    assert session.preset_turns == 2 and session.last_preset_key == "flow_1"
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_a_fallback_line_without_audio_replays_the_current_question(
    preset_dir: Path, monkeypatch: pytest.MonkeyPatch
):
    graph = _sample_compiled_graph()
    items = _speaking_items(graph)
    tone = _tone_pcm(0.4)
    for key, _item in items:
        if key != "flow_3":
            _write_wav(preset_dir / "s101" / f"{key}.wav", tone, 24000)

    async def _engine_down(text, cfg, **kwargs):
        raise RuntimeError("语音合成失败：TTS 引擎均不可用")

    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25, "silenceRetries": 1}, synth=_engine_down)
    rig.state.configs["tts"] = {"qianwenApiKey": "configured-but-down"}
    call_uuid = await rig.answer()
    recorded = _resampled(tone)

    await rig.executor.control_call(call_uuid, "customer_say", "是的，高三", record_customer_tts=False)  # -> node 2
    turn = await rig.executor.control_call(call_uuid, "customer_say", "今天天气不错啊", record_customer_tts=False)
    msg = turn["engineResult"]["messages"][0]
    assert msg["text"] == "在的，您请讲" and msg["presetKey"] == "fb_unknown_0" and msg["fallbackKey"] == "flow_2"
    assert turn["_replyPcm"] == recorded  # "sorry, I did not catch that" has no recording, so node 2 is asked again

    # The silence prompt has no recording either: it too repeats the last line the customer heard
    await wait_for(lambda: rig.ai_lines()[-1] == "您好，在吗", 5)
    assert rig.spoken[-1] == recorded and rig.synthesized == ["在的，您请讲", "您好，在吗"]
    session = rig.executor._calls[call_uuid]
    assert session.preset_turns == 4 and session.last_preset_key == "flow_2"  # greeting, node 2, and two replays
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_a_line_that_has_no_way_to_speak_gets_no_guards(monkeypatch: pytest.MonkeyPatch):
    # A pure WS line registers no hooks (yet): rather than logging prompts the customer never hears, it keeps
    # its previous behaviour
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25, "silenceHangupSeconds": 0.5})
    call_uuid = "call-ws-01"
    assert rig.start(call_uuid)["accepted"] is True
    await asyncio.wait_for(rig.executor.wait_opening_pcm(call_uuid, timeout=3.0), 6)
    assert await rig.executor.mark_media_connected(call_uuid) is True
    assert rig.executor._calls[call_uuid].guard_task is None
    await asyncio.sleep(2.5)
    assert rig.ai_lines() == [OPENING] and rig.ended() == []
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_the_heartbeat_survives_a_broken_guard_setting(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": "abc", "silenceHangupSeconds": 0.6})
    call_uuid = await rig.answer()
    await wait_for(lambda: rig.ended(), 6)  # the unparsable prompt timer fell back to its default; the rest still works
    assert "客户静默" in rig.ended()[0]["endReason"]
    await rig.close()


async def test_the_silence_clock_never_hangs_up_on_a_customer_who_is_speaking(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0, "silenceHangupSeconds": 0.4})
    call_uuid = await rig.answer()
    rig.busy = True
    await asyncio.sleep(2.5)
    assert rig.ended() == [] and rig.hangups == []
    rig.busy = False
    await wait_for(lambda: rig.ended(), 5)
    await rig.close()


async def test_a_prompt_that_cannot_be_voiced_is_neither_counted_nor_reported(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", tmp_path / "script_audio")  # no recordings at all
    call_executor_module._PRESET_PCM_CACHE.clear()

    async def _engine_down(text, cfg, **kwargs):
        raise RuntimeError("语音合成失败：TTS 引擎均不可用")

    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25}, synth=_engine_down)
    rig.state.configs["tts"] = {"qianwenApiKey": "configured-but-down"}
    call_uuid = await rig.answer()
    await asyncio.sleep(2.6)
    session = rig.executor._calls[call_uuid]
    assert "您好，在吗" in rig.synthesized  # the prompt was tried...
    assert rig.ai_lines() == [OPENING] and rig.spoken == []  # ...but nothing reached the line or the transcript
    assert session.silence_prompt_count == 0 and rig.ended() == []
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_the_interrupt_policy_follows_the_node_of_the_line_on_the_air(monkeypatch: pytest.MonkeyPatch):
    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25})
    call_uuid = await rig.answer()
    policy = rig.executor.interrupt_policy
    assert policy(call_uuid) == (True, 30)  # the opening node: interruptible from 30%
    await rig.executor.control_call(call_uuid, "customer_say", "是的，高三", record_customer_tts=False)  # -> node 2
    assert policy(call_uuid) == (False, 50)  # ...which may not be interrupted at all
    await wait_for(lambda: rig.ai_lines()[-1] == "您好，在吗", 5)  # a silence prompt goes on the air
    assert policy(call_uuid) == (True, 0)  # the customer may always answer a prompt
    await rig.executor.control_call(call_uuid, "customer_say", "今天天气不错啊", record_customer_tts=False)  # a dialogue line again
    assert policy(call_uuid) == (False, 50)
    assert policy("call-that-never-was") == (True, 0)
    await rig.close()


async def test_a_prompt_is_not_queued_behind_a_customer_who_started_talking_while_it_was_prepared(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
):
    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", tmp_path / "script_audio")  # no recordings at all
    call_executor_module._PRESET_PCM_CACHE.clear()
    preparing = asyncio.Event()

    async def _slow_engine(text, cfg, **kwargs):
        if text == "您好，在吗":  # the prompt (without recordings even the greeting is synthesised, and at once)
            preparing.set()
            await asyncio.sleep(0.6)  # synthesising it takes a moment...
        return _tone(0.2)

    rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25}, synth=_slow_engine)
    rig.state.configs["tts"] = {"qianwenApiKey": "configured-but-slow"}
    call_uuid = await rig.answer()
    await wait_for(preparing.is_set, 5)
    rig.busy = True  # ...and in that moment the customer starts talking
    await asyncio.sleep(1.2)
    session = rig.executor._calls[call_uuid]
    assert "您好，在吗" in rig.synthesized  # the prompt was prepared...
    assert rig.ai_lines() == [OPENING] and rig.spoken == []  # ...but it was not queued behind the customer's turn
    assert session.silence_prompt_count == 0 and not session.guard_line
    rig.busy = False
    await rig.executor.control_call(call_uuid, "hangup")
    await rig.close()


async def test_the_interrupt_policy_of_a_jump_chain_is_the_strictest_of_its_sentences(monkeypatch: pytest.MonkeyPatch):
    policies = {}
    for head_break in (False, True):
        rig = Rig(monkeypatch, guards={"silencePromptSeconds": 0.25})
        rig.graph = _graph_with_a_jump_chain(head_break)
        call_uuid = await rig.answer()
        turn = await rig.executor.control_call(call_uuid, "customer_say", "不需要", record_customer_tts=False)
        assert [m["text"] for m in turn["engineResult"]["messages"]] == [
            "同学家长您先别急着拒绝，", "就两分钟，我先把政策给您讲清楚可以吗？",
        ]
        policies[head_break] = rig.executor.interrupt_policy(call_uuid)
        await rig.executor.control_call(call_uuid, "hangup")
        await rig.close()
    # The question on the air is interruptible from 40% on its own; the line it belongs to also carries the jump
    # node's sentence, and while that may not be cut, nothing of the line is
    assert policies == {False: (False, 40), True: (True, 40)}
