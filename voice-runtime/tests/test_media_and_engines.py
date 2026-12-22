"""S5 tests: dual-track WAV recording, voice preview, /ws/media bidirectional audio, BGE rescue & LLM fallback."""
from __future__ import annotations

import asyncio
import json
import logging
import sys
import wave
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))
from app.dialogue_engine import DialogueEngine
from app.main import INTERNAL_TOKEN, create_app
from app.media_engines import BgeSemanticClient, LlmFallbackClient, pcm16_to_wav_bytes, synth_placeholder_pcm16, wav_bytes_to_pcm16
from app.media_gateway import CallAudioRecorder
from test_anti_jump_engine import _sample_compiled_graph


def test_stereo_wav_recorder_and_pcm_roundtrip(tmp_path: Path):
    rec = CallAudioRecorder("call-wav-001", recordings_dir=tmp_path)
    ai_pcm = synth_placeholder_pcm16("您好，请问家里孩子今年是高三吗？")
    cust_pcm = synth_placeholder_pcm16("是的，今年高三")
    rec.append_mono_turn("ai", ai_pcm)
    rec.append_mono_turn("customer", cust_pcm)
    rel_path = rec.finalize()
    assert rel_path == "/internal/v1/recordings/call-wav-001.wav"

    wav_file = tmp_path / "call-wav-001.wav"
    assert wav_file.is_file()
    with wave.open(str(wav_file), "rb") as wf:
        assert wf.getnchannels() == 2
        assert wf.getsampwidth() == 2
        assert wf.getframerate() == 8000
        assert wf.getnframes() > 8000

    # Round-trip WAV->PCM16 helper
    mono_wav = pcm16_to_wav_bytes(ai_pcm, 8000, channels=1)
    back = wav_bytes_to_pcm16(mono_wav, 8000)
    assert len(back) == len(ai_pcm)


@pytest.mark.asyncio
async def test_bge_semantic_rescue_and_llm_fallback_preserve_main_cursor():
    graph = _sample_compiled_graph()
    engine = DialogueEngine()
    init = engine.start_session(graph, {"name": "测试"}, tenant_id="1")
    sid = init["sessionId"]

    class FakeBge(BgeSemanticClient):
        async def _embed_texts(self, base_url, api_key, texts, http_client):
            # Make query match KB item "学费与收费标准" with high margin
            out = []
            for t in texts:
                if "费用怎么算" in t or "学费" in t:
                    out.append(np.array([1.0, 0.0, 0.0], dtype=np.float32))
                else:
                    out.append(np.array([0.0, 1.0, 0.0], dtype=np.float32))
            return out

    res_bge = await engine.step_session(
        sid,
        "你们这个费用怎么算呀",
        tenant_id="1",
        engine_configs={"bge": {"enabled": True, "url": "http://127.0.0.1:8100", "directThreshold": 0.82, "margin": 0.06}},
        bge_client=FakeBge(),
    )
    entry_id = graph["entryNodeId"]
    assert res_bge["decisionTrace"]["matchedBy"] == "BGE_KB"
    assert "TIER_2_BGE_SEMANTIC" in res_bge["decisionTrace"]["guardsTriggered"]
    # Guard 5: main cursor stays intact
    assert res_bge["decisionTrace"]["mainResumeNodeId"] == entry_id

    class FakeLlm(LlmFallbackClient):
        async def generate_reply(self, **kwargs):
            return "理解您的顾虑，我们可以先发一份免费的资料供您参考，方便吗？"

    # Remove SYS_UNKNOW target on entry node so Tier-3 LLM fallback triggers cleanly
    entry_node = graph["nodes"][str(entry_id)]
    for br in entry_node["branches"]:
        if br.get("sysName") == "SYS_UNKNOW":
            br["targetNodeId"] = None
    entry_node["repeatEnable"] = False

    res_llm = await engine.step_session(
        sid,
        "今天天气有点冷啊",
        tenant_id="1",
        engine_configs={"llm": {"enabled": True, "baseUrl": "https://api.example.com/v1", "apiKey": "sk-test", "model": "deepseek-chat"}},
        llm_client=FakeLlm(),
    )
    assert res_llm["decisionTrace"]["matchedBy"] == "LLM_FALLBACK"
    assert res_llm["decisionTrace"]["isLlm"] is True
    assert res_llm["decisionTrace"]["mainResumeNodeId"] == entry_id
    assert "GUARD_5_MAIN_CURSOR_LOCKED" in res_llm["decisionTrace"]["guardsTriggered"]


def test_ws_media_auth_handshake_and_voice_preview_api():
    app = create_app(auto_bootstrap=False)
    app.state.runtime.configs["tts"] = {"allowPlaceholderAudio": True}  # real media needs a speech engine; tests use the tone
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    with TestClient(app) as client:
        # 1. Voice preview generates & serves valid WAV bytes
        r_prev = client.get("/internal/v1/voices/99/preview.wav", headers=headers)
        assert r_prev.status_code == 200
        assert r_prev.content[:4] == b"RIFF"

        # 2. Recording path traversal rejected cleanly
        r_bad = client.get("/internal/v1/recordings/..bad.wav", headers=headers)
        assert r_bad.status_code == 422

        # 3. /ws/media rejects unauthorized connection (4401)
        with pytest.raises(Exception):
            with client.websocket_connect("/ws/media?token=wrong-token") as ws:
                ws.receive_text()

        # 4. /ws/media rejects unknown/unregistered call session (4404)
        with pytest.raises(Exception):
            with client.websocket_connect(f"/ws/media?token={INTERNAL_TOKEN}") as ws:
                ws.send_text(json.dumps({"type": "meta", "call_id": "ws-unknown-999", "stream_id": "s0", "ch": 1}))
                ws.receive_text()

        # 5. /ws/media accepts valid registered session + meta handshake -> media_ack -> ping/pong -> bye
        graph = _sample_compiled_graph()
        r_start = client.post(
            "/internal/v1/calls/start",
            headers=headers,
            json={
                "callUuid": "ws-media-001",
                "realMedia": True,
                "tenantId": "1",
                "scriptId": str(graph["scriptId"]),
                "phone": "13800138001",
                "customerName": "测试",
                "autoCustomer": False,
                "compiledGraph": graph,
            },
        )
        assert r_start.status_code == 200
        with client.websocket_connect(f"/ws/media?token={INTERNAL_TOKEN}") as ws:
            ws.send_text(json.dumps({"type": "meta", "call_id": "ws-media-001", "stream_id": "s1", "ch": 1}))
            ack = json.loads(ws.receive_text())
            assert ack["type"] == "media_ack"
            assert ack["call_id"] == "ws-media-001"
            ws.send_text(json.dumps({"type": "ping"}))
            seen_pong = False
            for _ in range(3):
                frame = json.loads(ws.receive_text())
                if frame["type"] == "pong":
                    seen_pong = True
                    break
            assert seen_pong is True
            ws.send_text(json.dumps({"type": "bye"}))


def test_script_audio_synth_upload_stream_and_delete(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    """End-to-end test for per-script node/kb audio synthesize, upload, list, stream, and delete."""
    import base64
    from app import media_gateway

    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", tmp_path / "script_audio")
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    with TestClient(app) as client:
        r_list0 = client.get("/internal/v1/script-audio/1", headers=headers)
        assert r_list0.status_code == 200
        assert r_list0.json()["items"] == {}
        assert client.get("/internal/v1/script-audio/1/flow_101", headers=headers).status_code == 404

        # 1. Synthesize real playable WAV (TTS mode)
        r_synth = client.post(
            "/internal/v1/script-audio/1/flow_101/synthesize",
            headers=headers,
            json={"text": "您好，这里是智能升学顾问，请问孩子今年高三吗？", "voiceCode": "longxiaochun", "mode": "tts"},
        )
        assert r_synth.status_code == 200
        item = r_synth.json()["item"]
        assert item["exists"] is True
        assert item["source"] == "tts"
        assert item["sizeBytes"] > 44

        r_wav = client.get("/internal/v1/script-audio/1/flow_101", headers=headers)
        assert r_wav.status_code == 200
        assert r_wav.headers["content-type"].startswith("audio/wav")
        assert r_wav.content[:4] == b"RIFF"

        # 2. Delete audio -> returns 404 on playback again
        r_del = client.delete("/internal/v1/script-audio/1/flow_101", headers=headers)
        assert r_del.status_code == 200
        assert r_del.json()["deleted"] is True
        assert client.get("/internal/v1/script-audio/1/flow_101", headers=headers).status_code == 404

        # 3. Re-upload recorded WAV & verify clone mode synthesis
        fake_wav = b"RIFF" + (36 + 640).to_bytes(4, "little") + b"WAVEfmt " + bytes(20) + b"data" + (640).to_bytes(4, "little") + bytes(640)
        r_up = client.post(
            "/internal/v1/script-audio/1/flow_101/upload",
            headers=headers,
            json={"audioBase64": base64.b64encode(fake_wav).decode("ascii"), "fileName": "mic.wav", "mimeType": "audio/wav", "durationMs": 400},
        )
        assert r_up.status_code == 200
        assert r_up.json()["item"]["source"] == "record"

        r_clone = client.post(
            "/internal/v1/script-audio/1/kb_5001/synthesize",
            headers=headers,
            json={"text": "我们的基础志愿指南是免费发送的。", "voiceCode": "clone:zhangsan", "mode": "clone"},
        )
        assert r_clone.status_code == 200
        assert r_clone.json()["item"]["source"] == "clone"

        r_list1 = client.get("/internal/v1/script-audio/1", headers=headers)
        assert set(r_list1.json()["items"].keys()) == {"flow_101", "kb_5001"}

        # 4. Reject non-audio payload (HTML/JS disguised as wav) & unsupported extension
        html_payload = base64.b64encode(b"<html><script>alert(1)</script></html>" * 2).decode("ascii")
        assert client.post(
            "/internal/v1/script-audio/1/flow_999/upload",
            headers=headers,
            json={"audioBase64": html_payload, "fileName": "evil.wav", "mimeType": "audio/wav"},
        ).status_code == 422
        assert client.post(
            "/internal/v1/script-audio/1/flow_999/upload",
            headers=headers,
            json={"audioBase64": html_payload, "fileName": "evil.html", "mimeType": "text/html"},
        ).status_code == 422


def test_voice_clone_reference_upload_preview_and_delete(tmp_path: Path, monkeypatch):
    """Verify clone reference audio upload, real WAV duration measurement, preview playback & delete cleanup."""
    import base64
    from fastapi.testclient import TestClient
    from app import media_gateway
    from app.main import INTERNAL_TOKEN, create_app

    monkeypatch.setattr(media_gateway, "VOICES_DIR", tmp_path / "voices")
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    # Build a valid 1-second 8kHz mono PCM16 WAV
    wav_1s = pcm16_to_wav_bytes(bytes(8000 * 2), sample_rate=8000, channels=1)

    with TestClient(app) as client:
        # 1. Upload clone reference WAV
        r_up = client.post(
            "/internal/v1/voices/77/reference",
            headers=headers,
            json={
                "audioBase64": base64.b64encode(wav_1s).decode("ascii"),
                "fileName": "lin_teacher.wav",
                "mimeType": "audio/wav",
                "providerEngine": "qianwen",
                "prefix": "linteacher",
            },
        )
        assert r_up.status_code == 200
        body = r_up.json()
        assert body["ok"] is True
        assert body["speechSeconds"] == 1.0
        assert body["refAudioPath"] == "/internal/v1/voices/77/reference"
        assert body["providerStatus"] == "local_ref"

        # 2. Preview (kind=ref & kind=auto) returns the uploaded reference WAV
        r_ref = client.get("/internal/v1/voices/77/preview.wav?kind=ref", headers=headers)
        assert r_ref.status_code == 200
        assert r_ref.content[:4] == b"RIFF"
        assert len(r_ref.content) == len(wav_1s)

        r_auto = client.get("/internal/v1/voices/77/preview.wav?kind=auto", headers=headers)
        assert r_auto.status_code == 200
        assert r_auto.content == wav_1s

        # 3. Reject disguised non-audio reference payload
        bad_b64 = base64.b64encode(b"<html>bad</html>" * 8).decode("ascii")
        assert client.post(
            "/internal/v1/voices/78/reference",
            headers=headers,
            json={"audioBase64": bad_b64, "fileName": "fake.wav", "mimeType": "audio/wav"},
        ).status_code == 422

        # 4. Delete voice assets -> ref preview returns 404
        r_del = client.delete("/internal/v1/voices/77", headers=headers)
        assert r_del.status_code == 200
        assert r_del.json()["deleted"] is True
        assert client.get("/internal/v1/voices/77/preview.wav?kind=ref", headers=headers).status_code == 404


def test_breeze_clone_multipart_protocol_and_no_silent_fake_fallback(tmp_path: Path, monkeypatch):
    """Verify Breeze /api/clone multipart protocol (sending real ref WAV & keeping 24kHz WAV) and strict error reporting."""
    import base64
    import httpx
    from fastapi.testclient import TestClient
    from app import media_gateway
    from app.main import INTERNAL_TOKEN, create_app

    monkeypatch.setattr(media_gateway, "VOICES_DIR", tmp_path / "voices")
    monkeypatch.setattr(media_gateway, "SCRIPT_AUDIO_DIR", tmp_path / "script_audio")
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    ref_wav = pcm16_to_wav_bytes(bytes(16000 * 2 * 2), sample_rate=16000, channels=1)  # 2.0s ref
    cloned_wav = pcm16_to_wav_bytes(bytes(24000 * 2 * 7), sample_rate=24000, channels=1)  # 7.0s 24kHz clone output

    captured: dict = {}

    class _FakeResp:
        def __init__(self, status_code: int, content: bytes = b"", text: str = ""):
            self.status_code = status_code
            self.content = content
            self.text = text

        def json(self):
            return {"detail": self.text}

    async def _fake_post(self, url, **kwargs):
        captured["url"] = url
        captured["params"] = kwargs.get("params")
        captured["data"] = kwargs.get("data")
        captured["files"] = kwargs.get("files")
        if captured.get("fail_422"):
            return _FakeResp(422, text="参考音频过短")
        return _FakeResp(200, content=cloned_wav)

    monkeypatch.setattr(httpx.AsyncClient, "post", _fake_post)

    with TestClient(app) as client:
        app.state.runtime.configs["tts"] = {
            "provider": "aliyun",
            "cloneEngine": "local",
            "breezeUrl": "http://127.0.0.1:8001",
            "qianwenApiKey": "",
        }
        # Upload reference WAV for voice #42
        r_ref = client.post(
            "/internal/v1/voices/42/reference",
            headers=headers,
            json={"audioBase64": base64.b64encode(ref_wav).decode("ascii"), "fileName": "ref.wav", "mimeType": "audio/wav"},
        )
        assert r_ref.status_code == 200

        # Clone-synthesize script utterance -> must POST /api/clone with ref WAV and return real 7.0s WAV!
        r_ok = client.post(
            "/internal/v1/script-audio/1/flow_101/synthesize",
            headers=headers,
            json={
                "text": "喂您好！这边是新远通升学规划中心，看到您之前关注过本科升学政策。",
                "voiceCode": "clone:admin:v1",
                "voiceProfileId": 42,
                "providerEngine": "qianwen",
                "mode": "clone",
            },
        )
        assert r_ok.status_code == 200
        item = r_ok.json()["item"]
        assert item["source"] == "clone"
        assert item["durationMs"] == 7000
        assert item["sizeBytes"] == len(cloned_wav)
        assert captured["url"] == "http://127.0.0.1:8001/api/clone"
        assert captured["params"] == {"format": "wav", "save": "false"}
        assert captured["data"]["language"] == "zh"
        assert captured["files"]["file"][1] == ref_wav

        # When Breeze returns 422, MUST fail with HTTP 502 + clear detail instead of saving fake 3s beep!
        captured["fail_422"] = True
        r_err = client.post(
            "/internal/v1/script-audio/1/flow_102/synthesize",
            headers=headers,
            json={
                "text": "测试报错透出",
                "voiceCode": "clone:admin:v1",
                "voiceProfileId": 42,
                "providerEngine": "local",
                "mode": "clone",
            },
        )
        assert r_err.status_code == 502
        assert "参考音频过短" in r_err.json()["detail"]
        assert client.get("/internal/v1/script-audio/1/flow_102", headers=headers).status_code == 404


def test_tts_engine_status_and_placeholder_rules(caplog: pytest.LogCaptureFixture):
    """A real person must never be played the placeholder tone: it is only for simulation and tests."""
    caplog.set_level(logging.WARNING)
    from app import media_engines

    # Nothing configured -> unavailable, with the reason (a bare NLS token is not enough)
    ok, why = media_engines.tts_engine_status({"provider": "aliyun"}, {"aliyunNlsToken": "x" * 32})
    assert not ok and "AppKey" in why
    assert media_engines.tts_engine_status({"provider": "aliyun"}, {"aliyunAppKey": "ak"}) == (True, "aliyun")
    assert media_engines.tts_engine_status({"qianwenApiKey": "k"}) == (True, "qianwen")
    # Cloned CosyVoice voices only exist behind Qianwen
    ok, why = media_engines.tts_engine_status({"provider": "aliyun"}, {"aliyunAppKey": "ak"}, voice_code="cosyvoice-v1-zhang")
    assert not ok and "通义千问" in why
    assert media_engines.tts_engine_status({"qianwenApiKey": "k"}, voice_code="cosyvoice-v1-zhang") == (True, "qianwen")
    assert media_engines.tts_engine_status({"allowPlaceholderAudio": True}) == (True, "placeholder")

    # Non-strict synthesis falls back to the tone but says so in the log; strict synthesis refuses
    media_engines._placeholder_warned_at = 0.0
    tone = asyncio.run(media_engines.synthesize_pcm16("测试占位", {"provider": "aliyun"}))
    assert tone and "placeholder tone" in caplog.text
    with pytest.raises(RuntimeError, match="占位音频"):
        asyncio.run(media_engines.synthesize_pcm16("测试占位", {"provider": "aliyun"}, strict=True))
    assert asyncio.run(media_engines.synthesize_pcm16("测试占位", {"allowPlaceholderAudio": True}, strict=True)) == tone


def test_real_media_call_is_refused_without_a_speech_engine():
    app = create_app(auto_bootstrap=False)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    graph = _sample_compiled_graph()
    body = {
        "callUuid": "call-no-tts-01",
        "tenantId": "1",
        "scriptId": str(graph["scriptId"]),
        "phone": "13800138001",
        "customerName": "测试",
        "autoCustomer": False,
        "compiledGraph": graph,
    }
    with TestClient(app) as client:
        r_real = client.post("/internal/v1/calls/start", headers=headers, json={**body, "realMedia": True})
        assert r_real.status_code == 502
        assert "语音合成(TTS)不可用" in r_real.json()["detail"] and "AI引擎配置" in r_real.json()["detail"]

        # A simulated call reaches nobody, so it still starts
        r_sim = client.post("/internal/v1/calls/start", headers=headers, json={**body, "callUuid": "call-no-tts-02"})
        assert r_sim.status_code == 200 and r_sim.json()["accepted"] is True
        client.post("/internal/v1/calls/call-no-tts-02/control", headers=headers, json={"action": "hangup"})
