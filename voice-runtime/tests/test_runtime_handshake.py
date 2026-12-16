from fastapi.testclient import TestClient

from app.main import INTERNAL_TOKEN, create_app
from app.state import pcm16_rms


def test_internal_token_guard_and_monotonic_version_reload():
    app = create_app(auto_bootstrap=False)
    client = TestClient(app)

    assert client.get("/health").status_code == 200
    assert client.get("/internal/v1/metrics").status_code == 401

    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    res = client.post(
        "/internal/v1/infra/reload",
        headers=headers,
        json={
            "infraVersion": 5,
            "configs": {"llm": {"model": "deepseek-chat"}},
            "lines": [{"id": 1, "name": "Line-1", "enabled": True, "mediaTransport": "rtp"}],
        },
    )
    assert res.status_code == 200
    assert res.json()["applied"] is True

    # Stale version 3 must be ignored
    stale = client.post(
        "/internal/v1/infra/reload",
        headers=headers,
        json={"infraVersion": 3, "configs": {}, "lines": []},
    )
    assert stale.status_code == 200
    assert stale.json()["applied"] is False

    metrics = client.get("/internal/v1/metrics", headers=headers).json()
    assert metrics["bootstrapped"] is True
    assert metrics["infraVersion"] == 5
    assert metrics["enabledLines"] == 1


def test_ssrf_metadata_blocked_and_tencent_asr_checked():
    app = create_app(auto_bootstrap=False)
    client = TestClient(app)
    headers = {"X-Internal-Token": INTERNAL_TOKEN}

    ssrf = client.post(
        "/internal/v1/health/bge",
        headers=headers,
        json={"url": "http://169.254.169.254/latest/meta-data"},
    ).json()
    assert ssrf["ok"] is False
    assert "受限" in ssrf["detail"]

    tencent = client.post(
        "/internal/v1/health/asr",
        headers=headers,
        json={"provider": "tencent", "tencentSecretId": "", "tencentSecretKey": ""},
    ).json()
    assert tencent["ok"] is False
    assert "腾讯云" in tencent["detail"]


def test_numpy_pcm16_rms_replaces_audioop():
    assert pcm16_rms(b"") == 0
    pcm = (1000).to_bytes(2, "little", signed=True) * 4
    assert pcm16_rms(pcm) == 1000
