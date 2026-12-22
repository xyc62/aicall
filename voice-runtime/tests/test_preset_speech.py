"""Pre-recorded node audio in live calls: the dialogue engine labels the lines, the executor plays the files."""
from __future__ import annotations

import asyncio
import copy
import math
import struct
import sys
import wave
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import app.call_executor as call_executor_module
import app.media_gateway as media_gateway
from app import media_engines
from app.call_executor import LiveCallExecutor, speech_gaps
from app.dialogue_engine import DialogueEngine
from app.media_engines import PCM_RATE
from app.state import RuntimeState
from test_anti_jump_engine import _sample_compiled_graph


def _tone_pcm(seconds: float, hz: float = 440.0, rate: int = 24000) -> bytes:
    n = int(seconds * rate)
    return struct.pack(f"<{n}h", *[int(9000 * math.sin(2 * math.pi * hz * i / rate)) for i in range(n)])


def _write_wav(path: Path, pcm: bytes, rate: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(rate)
        wf.writeframes(pcm)


def _speaking_items(graph: dict) -> list[tuple[str, dict]]:
    """(audio key, item) for every flow node and knowledge item that has a fixed line to speak."""
    nodes = [(f"flow_{n['id']}", n) for n in graph["nodes"].values() if str(n.get("aiword") or "").strip()]
    kbs = [
        (f"kb_{k['id']}", k)
        for k in (graph.get("knowledge") or graph.get("knowledgeBase") or [])
        if str((((k.get("voices") or [{}])[0]) or {}).get("text") or "").strip()
    ]
    return nodes + kbs


def _resampled(pcm: bytes, rate: int = 24000) -> bytes:
    import io

    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(rate)
        wf.writeframes(pcm)
    return media_engines.wav_bytes_to_pcm16(buf.getvalue(), PCM_RATE)


@pytest.fixture
def preset_dir(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", tmp_path / "script_audio")
    call_executor_module._PRESET_PCM_CACHE.clear()
    return tmp_path / "script_audio"


def _executor(state: RuntimeState) -> tuple[LiveCallExecutor, set]:
    async def _noop(_evt: dict) -> None:
        return None

    return LiveCallExecutor(state, DialogueEngine(), _noop), set()


def _spawn_into(bg: set, coro) -> asyncio.Task:
    task = asyncio.create_task(coro)
    bg.add(task)
    task.add_done_callback(bg.discard)
    return task


def _start(executor: LiveCallExecutor, bg: set, graph: dict, call_uuid: str = "call-preset-01") -> dict:
    return executor.start_call(
        call_uuid=call_uuid,
        tenant_id="1",
        script_id=str(graph["scriptId"]),
        graph=graph,
        phone="10086",
        customer_name="测试客户",
        auto_customer=False,
        real_media=True,
        spawn_fn=lambda coro: _spawn_into(bg, coro),
    )


async def test_engine_labels_the_lines_that_match_a_recording():
    engine = DialogueEngine()
    graph = _sample_compiled_graph()
    opening = engine.start_session(graph, {}, tenant_id="1", pinned=True)["messages"][0]
    assert opening["presetKey"] == "flow_1"  # the greeting is exactly node 1's recorded line

    # Once a variable is filled in, the words differ from the recording and it must not be played
    with_variable = copy.deepcopy(graph)
    with_variable["nodes"]["1"]["aiword"] = "您好{name}，请问孩子今年是高三吗？"
    msg = engine.start_session(with_variable, {"name": "王先生"}, tenant_id="1", pinned=True)["messages"][0]
    assert msg["text"] == "您好王先生，请问孩子今年是高三吗？" and "presetKey" not in msg


async def test_call_plays_the_recordings_and_never_synthesizes(preset_dir: Path, monkeypatch: pytest.MonkeyPatch):
    graph = _sample_compiled_graph()
    tone = _tone_pcm(1.2)  # 24 kHz mono, like the clone engine's output
    for key, _item in _speaking_items(graph):
        _write_wav(preset_dir / "s101" / f"{key}.wav", tone, 24000)
    synthesized: list[str] = []

    async def _fake_synth(text, cfg, **kwargs):
        synthesized.append(text)
        return b"\x00\x01" * 800

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _fake_synth)
    state = RuntimeState()
    state.configs["tts"] = {"provider": "aliyun"}  # no speech engine at all
    executor, bg = _executor(state)

    assert state.configs["tts"].get("allowPlaceholderAudio") is None
    res = _start(executor, bg, graph)
    assert res["accepted"] is True  # nothing to synthesize with, yet every line of this script is recorded
    opening = await asyncio.wait_for(executor.wait_opening_pcm("call-preset-01", timeout=3.0), 6)
    assert opening == _resampled(tone)
    assert len(opening) == int(1.2 * PCM_RATE) * 2  # resampled to the 8 kHz the line uses

    turn = await executor.control_call("call-preset-01", "customer_say", "是的，高三", record_customer_tts=False)  # -> node 2, as the line feeds it
    assert turn["ok"] and turn.get("_replyPcm") == _resampled(tone)
    assert [m["presetKey"] for m in turn["engineResult"]["messages"]] == ["flow_2"]
    assert synthesized == []  # the recordings were played, nothing was synthesized
    session = executor._calls["call-preset-01"]
    assert session.preset_turns == 2 and session.synth_turns == 0
    await executor.control_call("call-preset-01", "hangup")
    await asyncio.gather(*bg, return_exceptions=True)


async def test_line_without_recording_or_engine_is_left_unspoken(preset_dir: Path, monkeypatch: pytest.MonkeyPatch):
    graph = _sample_compiled_graph()
    items = _speaking_items(graph)
    for key, _item in items[:1]:
        _write_wav(preset_dir / "s101" / f"{key}.wav", _tone_pcm(0.4), 24000)

    async def _broken_synth(text, cfg, **kwargs):
        raise RuntimeError("语音合成失败：TTS 引擎均不可用")

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _broken_synth)
    state = RuntimeState()
    state.configs["tts"] = {"qianwenApiKey": "configured-but-down"}  # an engine is configured, so the gaps are allowed
    executor, bg = _executor(state)
    assert _start(executor, bg, graph)["accepted"] is True
    opening = await asyncio.wait_for(executor.wait_opening_pcm("call-preset-01", timeout=3.0), 6)
    assert opening == _resampled(_tone_pcm(0.4))
    turn = await executor.control_call("call-preset-01", "customer_say", "是的，高三", record_customer_tts=False)  # node 2 has no recording
    assert turn["ok"] and turn.get("_replyPcm") in (None, b"")  # unspoken, but the dialogue moved on
    assert turn["engineResult"]["currentNodeId"] == 2
    assert executor._calls["call-preset-01"].dialogue_session_id
    await executor.control_call("call-preset-01", "hangup")
    await asyncio.gather(*bg, return_exceptions=True)


async def test_real_call_without_a_speech_engine_needs_every_line_recorded(preset_dir: Path, monkeypatch: pytest.MonkeyPatch):
    graph = _sample_compiled_graph()
    items = _speaking_items(graph)
    assert len(items) >= 3
    _write_wav(preset_dir / "s101" / f"{items[0][0]}.wav", _tone_pcm(0.4), 24000)  # only the opening
    remaining_names = []
    for _key, item in items[1:]:
        remaining_names.append(str(item.get("name") or item.get("title")))
    assert speech_gaps(graph, "101") == remaining_names

    async def _fake_synth(text, cfg, **kwargs):
        return b"\x00\x01" * 800

    monkeypatch.setattr(call_executor_module, "synthesize_pcm16", _fake_synth)
    state = RuntimeState()
    state.configs["tts"] = {"provider": "aliyun"}
    executor, bg = _executor(state)
    res = _start(executor, bg, graph)
    assert res["accepted"] is False and not executor.has_call("call-preset-01")
    assert "没有预录音频" in res["detail"] and f"「{remaining_names[0]}」" in res["detail"] and "AI引擎配置" in res["detail"]

    state.configs["tts"] = {"qianwenApiKey": "k"}  # with an engine the unrecorded lines are simply synthesized
    assert _start(executor, bg, graph)["accepted"] is True
    await executor.control_call("call-preset-01", "hangup")
    await asyncio.gather(*bg, return_exceptions=True)
