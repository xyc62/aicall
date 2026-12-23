"""Tests for Option A: real cloud ASR/TTS wire protocols, recording cleanup & async /ws/media pipeline."""
from __future__ import annotations

import asyncio
import importlib
import json
import os
import sys
import time
import urllib.parse
from pathlib import Path
from typing import Any

import httpx
import numpy as np
import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))
from app import cloud_voice, media_gateway
from app import main as voice_main
from app.cloud_voice import (
    AliyunNlsTokenCache,
    QianwenTtsPool,
    build_aliyun_create_token_url,
    derive_qianwen_ws_url,
    parse_tencent_hotwords,
    resolve_qianwen_voice_and_model,
    sign_tencent_asr_url,
    transcribe_aliyun_nls,
    validate_outbound_url,
)
from app.main import INTERNAL_TOKEN, create_app
from app.media_gateway import cleanup_old_recordings
from app.state import RuntimeState
from test_anti_jump_engine import _sample_compiled_graph


def test_aliyun_create_token_url_signing_and_cache():
    url = build_aliyun_create_token_url(
        "LTAI5tTestKey",
        "TestSecret123",
        nonce="fixed-nonce-001",
        now=1700000000.0,
    )
    assert url.startswith("https://nls-meta.cn-shanghai.aliyuncs.com/?")
    parsed = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
    assert parsed["AccessKeyId"] == ["LTAI5tTestKey"]
    assert parsed["Action"] == ["CreateToken"]
    assert parsed["SignatureMethod"] == ["HMAC-SHA1"]
    assert parsed["Timestamp"] == ["2023-11-14T22:13:20Z"]
    assert parsed["SignatureNonce"] == ["fixed-nonce-001"]
    assert len(parsed["Signature"][0]) > 10

    # Deterministic for identical inputs
    url2 = build_aliyun_create_token_url(
        "LTAI5tTestKey",
        "TestSecret123",
        nonce="fixed-nonce-001",
        now=1700000000.0,
    )
    assert url == url2


@pytest.mark.asyncio
async def test_aliyun_nls_token_cache_resolves_and_caches():
    cache = AliyunNlsTokenCache()
    calls = {"count": 0}

    class FakeResp:
        def raise_for_status(self):
            return None

        def json(self):
            return {"Token": {"Id": f"tok-{calls['count']}", "ExpireTime": time.time() + 7200}}

    class FakeHttp:
        async def get(self, url, timeout=8.0):
            calls["count"] += 1
            return FakeResp()

    cfg = {"aliyunAccessKeyId": "ak-1", "aliyunAccessKeySecret": "sk-1"}
    t1 = await cache.resolve_token(cfg, http_client=FakeHttp())
    t2 = await cache.resolve_token(cfg, http_client=FakeHttp())
    assert t1 == "tok-1"
    assert t2 == "tok-1"
    assert calls["count"] == 1

    cache.invalidate(cfg)
    t3 = await cache.resolve_token(cfg, http_client=FakeHttp())
    assert t3 == "tok-2"
    assert calls["count"] == 2


def test_tencent_asr_url_signing_and_hotwords():
    assert parse_tencent_hotwords("学费, 优惠，高三\n学费；艺考") == "学费|5,优惠|5,高三|5,艺考|5"
    url, vid = sign_tencent_asr_url(
        "1300000001",
        "AKIDtest",
        "SecretKeyTest",
        {"engine_model_type": "8k_zh_large", "voice_format": 1, "input_sample_rate": 8000},
        timestamp=1700000000,
        expired=1700000900,
        nonce=123456,
        voice_id="vid-fixed",
    )
    assert vid == "vid-fixed"
    assert url.startswith("wss://asr.cloud.tencent.com/asr/v2/1300000001?")
    parsed = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
    assert parsed["secretid"] == ["AKIDtest"]
    assert parsed["engine_model_type"] == ["8k_zh_large"]
    assert parsed["voice_id"] == ["vid-fixed"]
    assert len(parsed["signature"][0]) > 10


@pytest.mark.asyncio
async def test_qianwen_tts_pool_duplex_synthesis_and_reuse(monkeypatch: pytest.MonkeyPatch):
    assert derive_qianwen_ws_url("https://dashscope.aliyuncs.com/api/v1") == "wss://dashscope.aliyuncs.com/api-ws/v1/inference"
    assert derive_qianwen_ws_url("http://127.0.0.1:9000/api/v1/") == "ws://127.0.0.1:9000/api-ws/v1/inference"

    connect_count = {"n": 0}
    sent_actions: list[str] = []

    class FakeWs:
        def __init__(self):
            self.open = True
            self._queue: list[Any] = []

        async def send(self, data: str):
            msg = json.loads(data)
            action = (msg.get("header") or {}).get("action")
            sent_actions.append(action)
            if action == "run-task":
                self._queue.append(json.dumps({"header": {"event": "task-started"}}))
            elif action == "finish-task":
                self._queue.append(b"\x01\x02\x03\x04" * 100)
                self._queue.append(json.dumps({"header": {"event": "task-finished"}}))

        async def recv(self):
            return self._queue.pop(0)

        async def close(self):
            self.open = False

    async def fake_connect(url, **kwargs):
        connect_count["n"] += 1
        return FakeWs()

    monkeypatch.setattr(cloud_voice.websockets, "connect", fake_connect)
    pool = QianwenTtsPool()
    cfg = {"qianwenApiKey": "sk-key-1", "defaultVoice": "longxiaochun", "speed": 1.0}
    pcm1 = await pool.synthesize("您好，请问方便吗？", cfg)
    pcm2 = await pool.synthesize("好的，感谢您的接听。", cfg)
    assert len(pcm1) == 400
    assert len(pcm2) == 400
    # Reused pooled WS connection for same key
    assert connect_count["n"] == 1
    assert sent_actions == ["run-task", "continue-task", "finish-task", "run-task", "continue-task", "finish-task"]

    # Rotating API key opens a fresh WS connection instead of reusing old key's socket
    pcm3 = await pool.synthesize("新密钥测试", {**cfg, "qianwenApiKey": "sk-key-2"})
    assert len(pcm3) == 400
    assert connect_count["n"] == 2
    await pool.aclose()


def test_cleanup_old_recordings_retention_and_cap(tmp_path: Path):
    old_file = tmp_path / "old-call.wav"
    old_file.write_bytes(b"RIFFold")
    old_ts = time.time() - 40 * 86400
    os.utime(old_file, (old_ts, old_ts))

    fresh_files = []
    for i in range(4):
        f = tmp_path / f"fresh-{i}.wav"
        f.write_bytes(b"RIFFfresh")
        ts = time.time() - (4 - i) * 60
        os.utime(f, (ts, ts))
        fresh_files.append(f)

    removed = cleanup_old_recordings(retention_days=30, max_files=2, recordings_dir=tmp_path)
    assert removed == 3  # 1 expired + 2 oldest over cap
    remaining = sorted(p.name for p in tmp_path.glob("*.wav"))
    assert remaining == ["fresh-2.wav", "fresh-3.wav"]


def _aged_wav(folder: Path, name: str, age_sec: float) -> Path:
    f = folder / name
    f.write_bytes(b"RIFF" + name.encode("ascii"))
    ts = time.time() - age_sec
    os.utime(f, (ts, ts))
    return f


def test_cleanup_old_recordings_one_hour_retention_keeps_fresh_and_active(tmp_path: Path):
    """Local WAVs are a short-lived fallback: after one hour they go, recent and in-call recordings stay."""
    _aged_wav(tmp_path, "two-hours-old.wav", 2 * 3600)
    _aged_wav(tmp_path, "sixty-five-min.wav", 65 * 60)
    _aged_wav(tmp_path, "thirty-min.wav", 30 * 60)
    _aged_wav(tmp_path, "just-ended.wav", 5)
    # Old by mtime, but the call is still running so its recorder must not be pulled out from under it
    _aged_wav(tmp_path, "live-call.wav", 3 * 3600)

    removed = cleanup_old_recordings(retention_seconds=3600, recordings_dir=tmp_path, active_uuids={"live-call"})

    assert removed == 2
    assert sorted(p.name for p in tmp_path.glob("*.wav")) == ["just-ended.wav", "live-call.wav", "thirty-min.wav"]


def test_cleanup_old_recordings_retention_seconds_overrides_days_and_clamps(tmp_path: Path):
    """retention_seconds wins over retention_days and is floored at one second."""
    _aged_wav(tmp_path, "two-hours-old.wav", 2 * 3600)

    # One hour of retention decides, although retention_days=30 on its own would have kept the file
    assert cleanup_old_recordings(retention_days=30, retention_seconds=3600, recordings_dir=tmp_path) == 1
    assert not (tmp_path / "two-hours-old.wav").exists()

    _aged_wav(tmp_path, "three-sec.wav", 3)
    _aged_wav(tmp_path, "brand-new.wav", 0.1)

    # A zero or negative retention is clamped to 1s instead of expiring everything, including brand-new files
    assert cleanup_old_recordings(retention_days=0, retention_seconds=-5, recordings_dir=tmp_path) == 1
    assert not (tmp_path / "three-sec.wav").exists()
    assert (tmp_path / "brand-new.wav").exists()


def test_recording_retention_defaults_to_one_hour_and_honours_env(monkeypatch: pytest.MonkeyPatch):
    var = "AICALL_RECORDING_RETENTION_SECONDS"
    original = os.environ.get(var)
    try:
        monkeypatch.delenv(var, raising=False)
        assert importlib.reload(voice_main).RECORDING_RETENTION_SECONDS == 3600

        monkeypatch.setenv(var, "900")
        assert importlib.reload(voice_main).RECORDING_RETENTION_SECONDS == 900

        # Never shorter than a minute, whatever the environment says
        monkeypatch.setenv(var, "5")
        assert importlib.reload(voice_main).RECORDING_RETENTION_SECONDS == 60
    finally:
        # Hand the module back exactly as the other tests found it
        if original is None:
            monkeypatch.delenv(var, raising=False)
        else:
            monkeypatch.setenv(var, original)
        importlib.reload(voice_main)


async def test_runtime_sweep_uses_one_hour_retention_and_protects_active_calls(monkeypatch: pytest.MonkeyPatch):
    """The maintenance loop must sweep with the seconds-based retention (no longer by days), skipping live calls."""
    sweeps: list[dict[str, Any]] = []

    def spy_cleanup(**kwargs: Any) -> int:
        sweeps.append(kwargs)
        return 0

    monkeypatch.setattr(voice_main, "cleanup_old_recordings", spy_cleanup)
    state = RuntimeState()
    state.active_calls["call-live-1"] = {}
    state.active_calls["call-live-2"] = {}

    await voice_main._cleanup_expired_recordings(state)

    assert len(sweeps) == 1
    assert sweeps[0] == {
        "retention_seconds": voice_main.RECORDING_RETENTION_SECONDS,
        "active_uuids": {"call-live-1", "call-live-2"},
    }


def _stub_fast_http_callbacks(monkeypatch: pytest.MonkeyPatch) -> None:
    class _OkResp:
        is_success = True
        status_code = 200

    async def _fake_post(self, url, *args, **kwargs):
        return _OkResp()

    monkeypatch.setattr(httpx.AsyncClient, "post", _fake_post)


def test_async_ws_media_nonblocking_ping_and_guard3_barge_in(monkeypatch: pytest.MonkeyPatch):
    """Verify /media/ingest alias, stereo left-channel extraction, non-blocking ping during slow ASR, and Guard 3 killAudio gate."""
    _stub_fast_http_callbacks(monkeypatch)
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    # Stub slow ASR with a clear SYS_ACCEPT utterance so Guard 3 permits barge-in while receive loop answers ping immediately
    asr_replies = iter(["是的，今年高三", "不需要谢谢"])

    async def fake_transcribe(pcm8: bytes, asr_cfg: dict, http_client: Any = None) -> str:
        await asyncio.sleep(0.15)
        return next(asr_replies, "不需要")

    monkeypatch.setattr(media_gateway, "transcribe_pcm16", fake_transcribe)

    graph = _sample_compiled_graph()
    # Set entry node isBreak=True & breakPercent=0 so valid customer barge-in triggers killAudio + playAudio
    entry = graph["nodes"][str(graph["entryNodeId"])]
    entry["isBreak"] = True
    entry["breakPercent"] = 0

    with TestClient(app) as client:
        # Load graph & start call session on runtime (autoCustomer=False so WS drives turns)
        r_load = client.post("/internal/v1/scripts/load", headers=headers, json=graph)
        assert r_load.status_code == 200

        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-async-ws-1",
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800001234",
                "customerName": "张先生",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        # Wait for simulated ring -> answered + opening TTS PCM generation
        time.sleep(0.7)

        # Connect via Chitu /media/ingest alias using stereo (ch=2) PCM
        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({"type": "meta", "uuid": "call-async-ws-1", "stream_id": "st-1", "ch": 2, "peer": "13800001234"}))
            ack = json.loads(ws.receive_text())
            assert ack["type"] == "media_ack"
            assert ack["stream_id"] == "st-1"

            # Opening audio is pushed immediately after media_ack
            opening = json.loads(ws.receive_text())
            assert opening["type"] == "playAudio"
            assert opening["stream_id"] == "st-1"

            # Send loud stereo speech on Left channel (customer) + silence on Right channel (AI), then silence to trigger VAD end
            t = np.arange(3200, dtype=np.float32)  # 400ms @ 8kHz
            loud_left = (np.sin(2.0 * np.pi * 440.0 * t / 8000.0) * 6000.0).astype("<i2")
            stereo_speech = np.zeros((3200, 2), dtype="<i2")
            stereo_speech[:, 0] = loud_left
            ws.send_bytes(stereo_speech.tobytes())

            stereo_silence = np.zeros((6400, 2), dtype="<i2")  # 800ms silence > default 650ms vadSilenceMs
            ws.send_bytes(stereo_silence.tobytes())

            # Immediately send ping while slow ASR (150ms) is in-flight -> pong arrives BEFORE worker finishes!
            ws.send_text(json.dumps({"type": "ping"}))
            received_types: list[str] = []
            for _ in range(4):
                frame = json.loads(ws.receive_text())
                received_types.append(frame["type"])
                if "playAudio" in received_types:
                    break

            assert "pong" in received_types
            # Because AI opening playback is still active & canInterrupt=True, Guard 3 allows barge-in -> killAudio emitted!
            assert "killAudio" in received_types
            assert "playAudio" in received_types
            assert received_types.index("pong") < received_types.index("playAudio")

            ws.send_text(json.dumps({"type": "bye"}))


def test_guard3_blocked_interrupt_does_not_emit_kill_audio(monkeypatch: pytest.MonkeyPatch):
    """When node sets canInterrupt=False during AI playback, Guard 3 drops the utterance and must NOT emit killAudio."""
    _stub_fast_http_callbacks(monkeypatch)
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    async def fake_transcribe(pcm8: bytes, asr_cfg: dict, http_client: Any = None) -> str:
        return "等一下"

    monkeypatch.setattr(media_gateway, "transcribe_pcm16", fake_transcribe)

    graph = _sample_compiled_graph()
    entry = graph["nodes"][str(graph["entryNodeId"])]
    entry["isBreak"] = False
    entry["breakPercent"] = 90

    with TestClient(app) as client:
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-async-ws-2",
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800005678",
                "customerName": "李女士",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        time.sleep(0.7)

        with client.websocket_connect(f"/ws/media?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({"type": "meta", "call_id": "call-async-ws-2", "stream_id": "st-2", "ch": 1}))
            assert json.loads(ws.receive_text())["type"] == "media_ack"
            assert json.loads(ws.receive_text())["type"] == "playAudio"

            # Trigger VAD while opening audio is still playing
            t = np.arange(3200, dtype=np.float32)
            speech = (np.sin(2.0 * np.pi * 440.0 * t / 8000.0) * 6000.0).astype("<i2")
            ws.send_bytes(speech.tobytes())
            ws.send_bytes(np.zeros(6400, dtype="<i2").tobytes())

            # Give worker time to run ASR + Guard 3 drop, then send ping and verify next frame is pong (NO killAudio!)
            time.sleep(0.15)
            ws.send_text(json.dumps({"type": "ping"}))
            frame = json.loads(ws.receive_text())
            assert frame["type"] == "pong"
            ws.send_text(json.dumps({"type": "bye"}))


@pytest.mark.asyncio
async def test_aliyun_token_error_sanitized_and_ws_retry_on_task_failed(monkeypatch: pytest.MonkeyPatch):
    # 1. HTTP 403 error must NOT leak AccessKeyId or Signature in exception string
    cache = AliyunNlsTokenCache()

    class BadHttp:
        async def get(self, url, timeout=8.0):
            req = httpx.Request("GET", url)
            resp = httpx.Response(403, request=req)
            resp.raise_for_status()

    with pytest.raises(RuntimeError) as ei:
        await cache.resolve_token(
            {"aliyunAccessKeyId": "LTAI_SECRET_AK", "aliyunAccessKeySecret": "SECRET_SK"},
            http_client=BadHttp(),
        )
    assert "LTAI_SECRET_AK" not in str(ei.value)
    assert "Signature=" not in str(ei.value)
    assert "HTTP 403" in str(ei.value)

    # 2. Aliyun NLS ASR retries once after TaskFailed invalid token
    attempts = {"ws": 0, "tok": 0}

    class FakeTokResp:
        def raise_for_status(self):
            return None

        def json(self):
            return {"Token": {"Id": f"tok-{attempts['tok']}", "ExpireTime": time.time() + 7200}}

    class FakeTokHttp:
        async def get(self, url, timeout=8.0):
            attempts["tok"] += 1
            return FakeTokResp()

    class FakeNlsWs:
        def __init__(self, fail_first: bool):
            self.fail_first = fail_first
            self._q: list[str] = []

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def send(self, data):
            if isinstance(data, str):
                msg = json.loads(data)
                name = (msg.get("header") or {}).get("name")
                if name == "StartTranscription":
                    if self.fail_first:
                        self._q.append(json.dumps({"header": {"name": "TaskFailed", "status": 40000001, "status_text": "Invalid token"}}))
                    else:
                        self._q.append(json.dumps({"header": {"name": "TranscriptionStarted"}}))
                elif name == "StopTranscription":
                    self._q.append(json.dumps({"header": {"name": "SentenceEnd"}, "payload": {"result": "您好请问学费多少"}}))
                    self._q.append(json.dumps({"header": {"name": "TranscriptionCompleted"}}))

        async def recv(self):
            return self._q.pop(0)

    def fake_ws_connect(url, **kwargs):
        attempts["ws"] += 1
        return FakeNlsWs(fail_first=(attempts["ws"] == 1))

    monkeypatch.setattr(cloud_voice.websockets, "connect", fake_ws_connect)
    cloud_voice._NLS_TOKEN_CACHE._cache.clear()
    txt = await transcribe_aliyun_nls(
        b"\x01\x02" * 400,
        {
            "aliyunAppKey": "app-1",
            "aliyunAccessKeyId": "ak-retry",
            "aliyunAccessKeySecret": "sk-retry",
            "aliyunNlsUrl": "wss://nls-gateway-cn-shanghai.aliyuncs.com/ws/v1",
        },
        http_client=FakeTokHttp(),
    )
    assert txt == "您好请问学费多少"
    assert attempts["ws"] == 2
    assert attempts["tok"] == 2


@pytest.mark.asyncio
async def test_ssrf_guard_qianwen_voice_model_and_cancel_cleanup(monkeypatch: pytest.MonkeyPatch):
    assert not await validate_outbound_url("ws://169.254.169.254/latest/meta-data", ("ws", "wss"))
    assert not await validate_outbound_url("wss://metadata.google.internal/v1", ("ws", "wss"))
    assert not await validate_outbound_url("ws://[::ffff:169.254.169.254]/x", ("ws", "wss"))
    assert derive_qianwen_ws_url("wss://dashscope.aliyuncs.com/api-ws/v1/inference") == "wss://dashscope.aliyuncs.com/api-ws/v1/inference"

    # Voice/model resolution
    assert resolve_qianwen_voice_and_model({"defaultVoice": "xiaoyun", "qianwenModel": "cosyvoice-v3"}) == ("longxiaochun", "cosyvoice-v2")
    assert resolve_qianwen_voice_and_model({}, "cosyvoice-v3-plus-myvoice") == ("cosyvoice-v3-plus-myvoice", "cosyvoice-v3-plus")

    # CancelledError closes WS cleanly instead of leaking
    closed = {"flag": False}

    class SlowWs:
        open = True

        async def send(self, data: str):
            return None

        async def recv(self):
            await asyncio.sleep(5.0)
            return "{}"

        async def close(self):
            closed["flag"] = True
            self.open = False

    async def fake_connect(url, **kwargs):
        return SlowWs()

    monkeypatch.setattr(cloud_voice.websockets, "connect", fake_connect)
    pool = QianwenTtsPool()
    task = asyncio.create_task(pool.synthesize("测试取消清理", {"qianwenApiKey": "sk-cancel"}))
    await asyncio.sleep(0.05)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert closed["flag"] is True


def test_ws_media_call_ended_exits_cleanly_without_blocking(monkeypatch: pytest.MonkeyPatch):
    """When customer triggers a hangup node, server emits hangup and closes WS without stalling ws.receive()."""
    _stub_fast_http_callbacks(monkeypatch)
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    async def fake_transcribe(pcm8: bytes, asr_cfg: dict, http_client: Any = None) -> str:
        return "不需要谢谢"

    monkeypatch.setattr(media_gateway, "transcribe_pcm16", fake_transcribe)
    graph = _sample_compiled_graph()
    graph["nodes"]["1"]["isBreak"] = True
    graph["nodes"]["1"]["breakPercent"] = 0

    with TestClient(app) as client:
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-async-hangup-3",
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800009999",
                "customerName": "王先生",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        with client.websocket_connect(f"/ws/media?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({"type": "meta", "call_id": "call-async-hangup-3", "stream_id": "st-3", "ch": 1}))
            assert json.loads(ws.receive_text())["type"] == "media_ack"
            assert json.loads(ws.receive_text())["type"] == "playAudio"

            t = np.arange(3200, dtype=np.float32)
            ws.send_bytes((np.sin(2.0 * np.pi * 440.0 * t / 8000.0) * 6000.0).astype("<i2").tobytes())
            ws.send_bytes(np.zeros(6400, dtype="<i2").tobytes())

            seen = []
            for _ in range(5):
                frame = json.loads(ws.receive_text())
                seen.append(frame["type"])
                if frame["type"] == "hangup":
                    break
            assert "hangup" in seen


def test_real_media_external_call_id_correlation_emits_answered_on_ws_connect(monkeypatch: pytest.MonkeyPatch):
    """When realMedia=True, session waits for Chitu audiows to connect with meta.uuid=externalCallId before firing call.answered."""
    callbacks: list[dict] = []

    class _OkResp:
        is_success = True
        status_code = 200

    async def _capture_post(self, url, *args, **kwargs):
        if "/callbacks/events" in str(url) and "json" in kwargs:
            callbacks.append(kwargs["json"])
        return _OkResp()

    monkeypatch.setattr(httpx.AsyncClient, "post", _capture_post)

    app = create_app(auto_bootstrap=False)
    app.state.runtime.configs["tts"] = {"allowPlaceholderAudio": True}  # real media needs a speech engine; tests use the tone
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    graph = _sample_compiled_graph()

    with TestClient(app) as client:
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-internal-real-01",
                "externalCallId": "chitu-ext-778899",
                "realMedia": True,
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800138777",
                "customerName": "赵总",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        # Bind externalCallId dynamically via /internal/v1/calls/{callUuid}/alias (pre-provision -> dial -> bind flow)
        r_alias = client.post(
            "/internal/v1/calls/call-internal-real-01/alias",
            headers=headers,
            json={"externalCallId": "chitu-ext-778899"},
        )
        assert r_alias.status_code == 200

        # No simulated call.answered before Chitu WS connects!
        time.sleep(0.15)
        assert not any(e.get("type") == "call.answered" for e in callbacks)

        # Chitu audiows connects using externalCallId as meta.uuid
        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({"type": "meta", "uuid": "chitu-ext-778899", "stream_id": "st-real", "ch": 2}))
            ack = json.loads(ws.receive_text())
            assert ack["type"] == "media_ack"
            assert ack["call_id"] == "call-internal-real-01"
            opening = json.loads(ws.receive_text())
            assert opening["type"] == "playAudio"
            assert isinstance(opening.get("data"), dict)
            assert opening["data"]["audioContentType"] == "raw"
            assert opening["data"]["sampleRate"] == 8000
            time.sleep(0.1)
            assert any(e.get("type") == "call.answered" and e.get("callUuid") == "call-internal-real-01" for e in callbacks)
            ws.send_text(json.dumps({"type": "bye"}))


@pytest.mark.asyncio
async def test_chitu_1109_play_audio_schema_and_pacing_cancel():
    """Verify Chitu 11-09 nested playAudio schema, >=320B zero-padding, and interruptible inter-chunk pacing."""
    import base64

    frame = media_gateway.build_chitu_play_audio_frame(b"\x01\x02" * 50, "st-pad")
    assert frame["type"] == "playAudio"
    assert frame["stream_id"] == "st-pad"
    assert frame["data"]["audioContentType"] == "raw"
    assert frame["data"]["sampleRate"] == 8000
    raw = base64.b64decode(frame["data"]["audioContent"])
    assert len(raw) == 320  # padded to Chitu minimum 320B
    assert raw[:100] == b"\x01\x02" * 50

    # Test pacing cancellation: 2 chunks (~10s) cancelled after first chunk -> second chunk never sent
    sent_frames: list[dict[str, Any]] = []
    pace_event = asyncio.Event()
    stop_event = asyncio.Event()
    tx_state: dict[str, Any] = {"gen": 1, "pace_event": pace_event, "play_until": 0.0}
    playback_state: dict[str, float] = {"start": 0.0, "dur": 0.0}

    class FakeWs:
        async def send_text(self, raw_text: str) -> None:
            sent_frames.append(json.loads(raw_text))
            # Immediately signal barge-in cancellation right after chunk 1 is dispatched
            tx_state["gen"] += 1
            pace_event.set()

    long_pcm = b"\x00\x01" * (8000 * 10)  # 10s mono -> 2 chunks (6s + 4s)
    t0 = time.monotonic()
    total_dur = await media_gateway._send_play_audio_paced(
        FakeWs(),
        asyncio.Lock(),
        long_pcm,
        "st-pace",
        stop_event=stop_event,
        tx_state=tx_state,
        playback_state=playback_state,
    )
    elapsed = time.monotonic() - t0
    assert total_dur == pytest.approx(10.0, abs=0.01)
    assert len(sent_frames) == 1
    assert len(base64.b64decode(sent_frames[0]["data"]["audioContent"])) == media_gateway.PLAY_CHUNK_BYTES
    assert elapsed < 0.5  # cancelled immediately without sleeping full 6s


def test_chitu_1109_dynamic_channel_echo_suppression_and_loud_escape(monkeypatch: pytest.MonkeyPatch):
    """Verify right_channel='peer' dynamic channel selection, playback echo suppression, and loud barge-in escape."""
    import base64

    assert media_gateway.resolve_peer_channel_index({"left_channel": "peer", "right_channel": "self"}) == 0
    assert media_gateway.resolve_peer_channel_index({"left_channel": "self", "right_channel": "peer"}) == 1

    _stub_fast_http_callbacks(monkeypatch)
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    asr_calls: list[int] = []

    async def fake_transcribe(pcm8: bytes, asr_cfg: dict, http_client: Any = None) -> str:
        asr_calls.append(len(pcm8))
        return "是的，今年高三"

    monkeypatch.setattr(media_gateway, "transcribe_pcm16", fake_transcribe)

    graph = _sample_compiled_graph()
    entry = graph["nodes"][str(graph["entryNodeId"])]
    entry["isBreak"] = True
    entry["breakPercent"] = 0

    with TestClient(app) as client:
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-chitu-echo-1",
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800007777",
                "customerName": "王先生",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        time.sleep(0.7)

        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({
                "type": "meta",
                "uuid": "call-chitu-echo-1",
                "stream_id": "st-echo",
                "ch": 2,
                "left_channel": "self",
                "right_channel": "peer",
            }))
            ack = json.loads(ws.receive_text())
            assert ack["type"] == "media_ack"
            assert ack["peer_channel"] == 1
            opening = json.loads(ws.receive_text())
            assert opening["type"] == "playAudio"
            assert opening["data"]["audioContentType"] == "raw"
            assert len(base64.b64decode(opening["data"]["audioContent"])) >= 320

            # 1. Send low-level echo on RIGHT channel (amp=620 -> RMS ~438 > vad_thr 420, < 2*420=840)
            #    while AI playback is active -> MUST be suppressed (no ASR call, no killAudio)
            t_echo = np.arange(3200, dtype=np.float32)
            echo_right = (np.sin(2.0 * np.pi * 440.0 * t_echo / 8000.0) * 620.0).astype("<i2")
            stereo_echo = np.zeros((3200, 2), dtype="<i2")
            stereo_echo[:, 1] = echo_right
            ws.send_bytes(stereo_echo.tobytes())
            ws.send_bytes(np.zeros((6400, 2), dtype="<i2").tobytes())
            ws.send_text(json.dumps({"type": "ping"}))
            assert json.loads(ws.receive_text())["type"] == "pong"
            assert len(asr_calls) == 0

            # 2. Send loud barge-in on RIGHT channel in realistic 20ms (160-sample) chunks (15 chunks = 300ms) + 800ms silence
            #    -> MUST escape half-duplex gate, invoke ASR (with head replay buffer), emit killAudio + playAudio
            t_loud = np.arange(2400, dtype=np.float32)
            loud_right = (np.sin(2.0 * np.pi * 440.0 * t_loud / 8000.0) * 6500.0).astype("<i2")
            stereo_loud = np.zeros((2400, 2), dtype="<i2")
            stereo_loud[:, 1] = loud_right
            loud_bytes = stereo_loud.tobytes()
            for off in range(0, len(loud_bytes), 640):
                ws.send_bytes(loud_bytes[off : off + 640])
            ws.send_bytes(np.zeros((6400, 2), dtype="<i2").tobytes())

            seen_types: list[str] = []
            for _ in range(4):
                f = json.loads(ws.receive_text())
                seen_types.append(f["type"])
                if f["type"] == "playAudio":
                    assert f["data"]["audioContentType"] == "raw"
                    break
            assert "killAudio" in seen_types
            assert "playAudio" in seen_types
            assert len(asr_calls) == 1
            # Verify utterance includes head replay + loud speech without runaway duplication
            assert asr_calls[0] >= 2400 * 2
            ws.send_text(json.dumps({"type": "bye"}))


def test_chitu_1109_reconnect_grace_window_resume_and_ended_storm_guard(monkeypatch: pytest.MonkeyPatch):
    """Unexpected WS drop preserves session within grace window for resume=true; post-bye reconnect returns 4404."""
    from starlette.websockets import WebSocketDisconnect

    _stub_fast_http_callbacks(monkeypatch)
    app = create_app(auto_bootstrap=False)
    app.state.runtime.configs["tts"] = {"allowPlaceholderAudio": True}  # real media needs a speech engine; tests use the tone
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    graph = _sample_compiled_graph()

    with TestClient(app) as client:
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "call-chitu-resume-1",
                "externalCallId": "fs-resume-999",
                "realMedia": True,
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800009999",
                "customerName": "陈女士",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200

        # 1. Connect, get opening playAudio, send 2 frames, then disconnect WITHOUT bye
        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws1:
            ws1.send_text(json.dumps({
                "type": "meta",
                "uuid": "fs-resume-999",
                "call_id": "fs-resume-999",
                "stream_id": "fs-resume-999",
                "ch": 2,
                "seq": 0,
            }))
            ack1 = json.loads(ws1.receive_text())
            assert ack1["type"] == "media_ack"
            assert ack1["resumed"] is False
            opening = json.loads(ws1.receive_text())
            assert opening["type"] == "playAudio"
            ws1.send_bytes(np.zeros((160, 2), dtype="<i2").tobytes())
            ws1.send_bytes(np.zeros((160, 2), dtype="<i2").tobytes())

        # 2. Reconnect within 5s grace window with resume=true & seq=0 (retransmit from frame 0) -> must dedup 2 frames & NOT replay opening!
        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws2:
            ws2.send_text(json.dumps({
                "type": "meta",
                "uuid": "fs-resume-999",
                "call_id": "fs-resume-999",
                "stream_id": "fs-resume-999",
                "ch": 2,
                "resume": True,
                "seq": 0,
            }))
            ack2 = json.loads(ws2.receive_text())
            assert ack2["type"] == "media_ack"
            assert ack2["resumed"] is True
            # Send 2 duplicate frames + 1 fresh frame; rx_ledger should increase by ONLY 1 mono frame (320B)
            before_bytes = app.state.runtime._ws_rx_ledger["call-chitu-resume-1"][1]
            ws2.send_bytes(np.zeros((160, 2), dtype="<i2").tobytes())
            ws2.send_bytes(np.zeros((160, 2), dtype="<i2").tobytes())
            ws2.send_bytes(np.zeros((160, 2), dtype="<i2").tobytes())
            # Send ping immediately: next message must be pong (NOT duplicate opening playAudio)
            ws2.send_text(json.dumps({"type": "ping"}))
            assert json.loads(ws2.receive_text())["type"] == "pong"
            after_bytes = app.state.runtime._ws_rx_ledger["call-chitu-resume-1"][1]
            assert after_bytes - before_bytes == 320
            ws2.send_text(json.dumps({"type": "bye"}))

        # 3. After bye, reconnect storm for same call_id must be rejected with close code 4404
        time.sleep(0.1)
        with client.websocket_connect(f"/media/ingest?token={INTERNAL_TOKEN}") as ws3:
            ws3.send_text(json.dumps({
                "type": "meta",
                "uuid": "fs-resume-999",
                "call_id": "fs-resume-999",
                "stream_id": "fs-resume-999",
                "resume": True,
            }))
            with pytest.raises(WebSocketDisconnect) as wd:
                ws3.receive_text()
            assert wd.value.code == 4404
