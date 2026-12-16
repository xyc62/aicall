"""Real cloud ASR & TTS wire-protocol adapters for AICall voice-runtime (Py3.13 native async, zero vendor SDKs).

Aligned with proven aisip production protocols:
1. Aliyun NLS WSS (SpeechTranscriber + SpeechSynthesizer) + RFC3986 HMAC-SHA1 CreateToken auto-renewal & retry
2. Tencent Cloud Real-Time ASR WSS v2 (HMAC-SHA1 signed URL, 8k_zh_large PCM, 160ms pacing, error code translation)
3. Qianwen DashScope Full-Duplex WS TTS (run-task / continue-task / finish-task, cosyvoice-v2 / v3, bounded pool)
4. Shared async SSRF outbound URL validator (http/https/ws/wss, blocks link-local/metadata/IPv4-mapped IPv6)
"""
from __future__ import annotations

import asyncio
import base64
import contextlib
import hashlib
import hmac
import ipaddress
import json
import logging
import random
import re
import socket
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from typing import Any

import httpx
import websockets

log = logging.getLogger("aicall.cloud_voice")

PCM_RATE = 8000
CHUNK_BYTES_160MS = PCM_RATE * 2 * 160 // 1000  # 2560 bytes

_BLOCKED_HOSTS = frozenset({"0.0.0.0", "metadata.google.internal", "metadata.goog", "metadata"})


async def validate_outbound_url(
    raw_url: str,
    allowed_schemes: tuple[str, ...] = ("http", "https", "ws", "wss"),
    *,
    block_private: bool = False,
    require_dns: bool = False,
) -> bool:
    """Async SSRF guard: rejects invalid schemes, cloud metadata hosts, link-local & unspecified IPs (incl. IPv4-mapped IPv6).

    When block_private=True, also rejects loopback, RFC1918 private, and reserved IP ranges (for public callback/media URLs).
    """
    parsed = urllib.parse.urlparse((raw_url or "").strip())
    if parsed.scheme.lower() not in allowed_schemes:
        return False
    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not host or host in _BLOCKED_HOSTS or host.startswith("metadata."):
        return False
    if block_private and host in ("localhost", "localhost.localdomain"):
        return False

    def _bad_ip(addr_str: str) -> bool:
        try:
            ip = ipaddress.ip_address(addr_str.split("%", 1)[0])
        except ValueError:
            return True
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
            ip = ip.ipv4_mapped
        if ip.is_link_local or ip.is_unspecified or ip.is_multicast:
            return True
        if block_private and (ip.is_private or ip.is_loopback or ip.is_reserved):
            return True
        return False

    try:
        ipaddress.ip_address(host.split("%", 1)[0])
        return not _bad_ip(host)
    except ValueError:
        pass

    loop = asyncio.get_running_loop()
    default_port = 443 if parsed.scheme.lower() in ("https", "wss") else 80
    try:
        infos = await loop.getaddrinfo(host, parsed.port or default_port, proto=socket.IPPROTO_TCP)
    except OSError:
        return not require_dns
    if not infos and require_dns:
        return False
    for info in infos:
        if _bad_ip(str(info[4][0])):
            return False
    return True


def _merge_non_empty(*dicts: dict[str, Any]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for d in dicts:
        if not isinstance(d, dict):
            continue
        for k, v in d.items():
            if v is not None and (not isinstance(v, str) or v.strip() != ""):
                out[k] = v
    return out


# ==================== 1. Aliyun NLS Token Auto-Renewal + WSS ASR/TTS ====================

NLS_TOKEN_URL = "https://nls-meta.cn-shanghai.aliyuncs.com/"
NLS_TOKEN_VERSION = "2019-02-25"
NLS_REFRESH_AHEAD_S = 3600.0
DEFAULT_NLS_WS_URL = "wss://nls-gateway-cn-shanghai.aliyuncs.com/ws/v1"


def _rfc3986_encode(text: str) -> str:
    return urllib.parse.quote(str(text), safe="-_.~")


def build_aliyun_create_token_url(
    access_key_id: str,
    access_key_secret: str,
    *,
    nonce: str | None = None,
    now: float | None = None,
) -> str:
    """Build signed Aliyun NLS CreateToken RPC URL (HMAC-SHA1, RFC3986 percent-encoding)."""
    params = {
        "AccessKeyId": access_key_id,
        "Action": "CreateToken",
        "Format": "JSON",
        "RegionId": "cn-shanghai",
        "SignatureMethod": "HMAC-SHA1",
        "SignatureNonce": nonce or uuid.uuid4().hex,
        "SignatureVersion": "1.0",
        "Timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now if now is not None else time.time())),
        "Version": NLS_TOKEN_VERSION,
    }
    canonical = "&".join(f"{_rfc3986_encode(k)}={_rfc3986_encode(v)}" for k, v in sorted(params.items()))
    string_to_sign = "GET&%2F&" + _rfc3986_encode(canonical)
    digest = hmac.new((access_key_secret + "&").encode("utf-8"), string_to_sign.encode("utf-8"), hashlib.sha1).digest()
    params["Signature"] = base64.b64encode(digest).decode("ascii")
    query = "&".join(f"{_rfc3986_encode(k)}={_rfc3986_encode(v)}" for k, v in sorted(params.items()))
    return NLS_TOKEN_URL + "?" + query


class AliyunNlsTokenCache:
    """Caches 24h NLS token per (ak, sk) pair and renews 1h ahead of expiry without ever leaking signed URLs."""

    def __init__(self) -> None:
        self._cache: dict[tuple[str, str], tuple[str, float]] = {}
        self._lock = asyncio.Lock()

    async def resolve_token(self, cfg: dict[str, Any], http_client: httpx.AsyncClient | None = None) -> str:
        ak = str(cfg.get("aliyunAccessKeyId") or "").strip()
        sk = str(cfg.get("aliyunAccessKeySecret") or "").strip()
        if not (ak and sk):
            return str(cfg.get("aliyunNlsToken") or "").strip()

        key = (ak, sk)
        cached = self._cache.get(key)
        if cached and time.time() < cached[1] - NLS_REFRESH_AHEAD_S:
            return cached[0]

        async with self._lock:
            cached = self._cache.get(key)
            if cached and time.time() < cached[1] - NLS_REFRESH_AHEAD_S:
                return cached[0]
            url = build_aliyun_create_token_url(ak, sk)
            try:
                if http_client is not None:
                    resp = await http_client.get(url, timeout=8.0)
                else:
                    async with httpx.AsyncClient(timeout=8.0, trust_env=False) as temp:
                        resp = await temp.get(url)
                resp.raise_for_status()
            except httpx.HTTPStatusError as exc:
                # Never re-raise raw httpx error (it contains signed AccessKeyId/Signature query string)
                raise RuntimeError(f"Aliyun NLS CreateToken HTTP {exc.response.status_code}") from None
            except httpx.HTTPError as exc:
                raise RuntimeError(f"Aliyun NLS CreateToken network error: {exc.__class__.__name__}") from None

            tok = (resp.json() or {}).get("Token") or {}
            token_id = str(tok.get("Id") or "")
            expire = float(tok.get("ExpireTime") or 0.0)
            if not token_id or not expire:
                raise RuntimeError("Aliyun NLS CreateToken returned empty token")
            self._cache[key] = (token_id, expire)
            return token_id

    def invalidate(self, cfg: dict[str, Any]) -> bool:
        ak = str(cfg.get("aliyunAccessKeyId") or "").strip()
        sk = str(cfg.get("aliyunAccessKeySecret") or "").strip()
        if ak and sk:
            self._cache.pop((ak, sk), None)
            return True
        return False


_NLS_TOKEN_CACHE = AliyunNlsTokenCache()


def _is_ws_auth_error(exc: Exception) -> bool:
    resp = getattr(exc, "response", None)
    status = getattr(resp, "status_code", None) or getattr(exc, "status_code", None)
    return status in (401, 403)


async def transcribe_aliyun_nls(
    pcm8: bytes,
    asr_cfg: dict[str, Any],
    http_client: httpx.AsyncClient | None = None,
) -> str:
    """Real Aliyun NLS SpeechTranscriber over native WebSocket (8kHz s16le PCM) with 1-time token refresh retry."""
    app_key = str(asr_cfg.get("aliyunAppKey") or "").strip()
    if not app_key or not pcm8:
        return ""

    ws_url = str(asr_cfg.get("aliyunNlsUrl") or DEFAULT_NLS_WS_URL).strip()
    if not await validate_outbound_url(ws_url, ("ws", "wss")):
        log.warning("Blocked unsafe Aliyun NLS WS URL")
        return ""

    for attempt in range(2):
        sentences: list[str] = []
        last_partial = ""
        retry_token = False
        try:
            token = await _NLS_TOKEN_CACHE.resolve_token(asr_cfg, http_client=http_client)
            if not token:
                return ""
            task_id = uuid.uuid4().hex

            def _hdr(name: str) -> dict[str, str]:
                return {
                    "message_id": uuid.uuid4().hex,
                    "task_id": task_id,
                    "namespace": "SpeechTranscriber",
                    "name": name,
                    "appkey": app_key,
                }

            async with websockets.connect(
                ws_url,
                additional_headers={"X-NLS-Token": token},
                open_timeout=5.0,
                close_timeout=2.0,
            ) as ws:
                start_payload: dict[str, Any] = {
                    "format": "pcm",
                    "sample_rate": PCM_RATE,
                    "enable_intermediate_result": True,
                    "enable_punctuation_prediction": True,
                    "enable_inverse_text_normalization": True,
                }
                vocab_id = str(asr_cfg.get("vocabularyId") or "").strip()
                if vocab_id:
                    start_payload["vocabulary_id"] = vocab_id
                await ws.send(json.dumps({"header": _hdr("StartTranscription"), "payload": start_payload}))

                started = False
                deadline = time.monotonic() + 4.0
                while time.monotonic() < deadline:
                    raw = await asyncio.wait_for(ws.recv(), timeout=max(0.5, deadline - time.monotonic()))
                    if not isinstance(raw, str):
                        continue
                    evt = json.loads(raw)
                    hdr = evt.get("header") or {}
                    name = hdr.get("name") or ""
                    if name == "TranscriptionStarted":
                        started = True
                        break
                    if name == "TaskFailed":
                        status_text = str(hdr.get("status_text") or "")
                        if "token" in status_text.lower() or int(hdr.get("status") or 0) in (40000001, 41010101):
                            retry_token = _NLS_TOKEN_CACHE.invalidate(asr_cfg)
                        log.warning("Aliyun NLS ASR TaskFailed: %s", status_text)
                        break
                if not started:
                    if retry_token and attempt == 0:
                        continue
                    return ""

                for offset in range(0, len(pcm8), CHUNK_BYTES_160MS):
                    await ws.send(pcm8[offset : offset + CHUNK_BYTES_160MS])
                await ws.send(json.dumps({"header": _hdr("StopTranscription"), "payload": {}}))

                end_deadline = time.monotonic() + 4.0
                while time.monotonic() < end_deadline:
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=max(0.2, end_deadline - time.monotonic()))
                    except asyncio.TimeoutError:
                        break
                    if not isinstance(raw, str):
                        continue
                    evt = json.loads(raw)
                    hdr = evt.get("header") or {}
                    payload = evt.get("payload") or {}
                    name = hdr.get("name") or ""
                    text = str(payload.get("result") or "").strip()
                    if name == "SentenceEnd" and text:
                        sentences.append(text)
                    elif name == "TranscriptionResultChanged" and text:
                        last_partial = text
                    elif name == "TaskFailed":
                        status_text = str(hdr.get("status_text") or "")
                        if "token" in status_text.lower():
                            retry_token = _NLS_TOKEN_CACHE.invalidate(asr_cfg)
                        break
                    elif name == "TranscriptionCompleted":
                        break
        except Exception as exc:  # noqa: BLE001
            partial_out = "".join(sentences).strip() or last_partial
            if partial_out:
                return partial_out
            if attempt == 0 and _is_ws_auth_error(exc) and _NLS_TOKEN_CACHE.invalidate(asr_cfg):
                continue
            log.warning("Aliyun NLS ASR error: %s", exc.__class__.__name__)
            return ""

        out = "".join(sentences).strip() or last_partial
        if out or not (retry_token and attempt == 0):
            return out
    return ""


async def synthesize_aliyun_nls(
    text: str,
    tts_cfg: dict[str, Any],
    asr_cfg: dict[str, Any],
    voice: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> bytes:
    """Real Aliyun NLS SpeechSynthesizer over native WebSocket (returns 8kHz s16le mono PCM) with token refresh retry."""
    merged = _merge_non_empty(asr_cfg, tts_cfg)
    app_key = str(merged.get("aliyunAppKey") or "").strip()
    if not app_key or not text.strip():
        return b""

    ws_url = str(merged.get("aliyunNlsUrl") or DEFAULT_NLS_WS_URL).strip()
    if not await validate_outbound_url(ws_url, ("ws", "wss")):
        log.warning("Blocked unsafe Aliyun NLS TTS WS URL")
        return b""

    voice_name = (voice or str(tts_cfg.get("defaultVoice") or "xiaoyun")).strip()
    speed = float(tts_cfg.get("speed") or 1.0)
    speech_rate = max(-500, min(500, int((speed - 1.0) * 500)))

    for attempt in range(2):
        pcm_out = bytearray()
        retry_token = False
        try:
            token = await _NLS_TOKEN_CACHE.resolve_token(merged, http_client=http_client)
            if not token:
                return b""
            task_id = uuid.uuid4().hex
            async with websockets.connect(
                ws_url,
                additional_headers={"X-NLS-Token": token},
                open_timeout=5.0,
                close_timeout=2.0,
            ) as ws:
                req = {
                    "header": {
                        "message_id": uuid.uuid4().hex,
                        "task_id": task_id,
                        "namespace": "SpeechSynthesizer",
                        "name": "StartSynthesis",
                        "appkey": app_key,
                    },
                    "payload": {
                        "text": text.strip(),
                        "voice": voice_name,
                        "format": "pcm",
                        "sample_rate": PCM_RATE,
                        "volume": 50,
                        "speech_rate": speech_rate,
                        "pitch_rate": 0,
                    },
                }
                await ws.send(json.dumps(req, ensure_ascii=False))
                deadline = time.monotonic() + 10.0
                while time.monotonic() < deadline:
                    raw = await asyncio.wait_for(ws.recv(), timeout=max(0.5, deadline - time.monotonic()))
                    if isinstance(raw, (bytes, bytearray)):
                        pcm_out.extend(raw)
                    elif isinstance(raw, str):
                        evt = json.loads(raw)
                        hdr = evt.get("header") or {}
                        name = hdr.get("name") or ""
                        if name == "SynthesisCompleted":
                            break
                        if name == "TaskFailed":
                            status_text = str(hdr.get("status_text") or "")
                            if "token" in status_text.lower() or int(hdr.get("status") or 0) in (40000001, 41010101):
                                retry_token = _NLS_TOKEN_CACHE.invalidate(merged)
                            log.warning("Aliyun NLS TTS TaskFailed: %s", status_text)
                            pcm_out.clear()
                            break
        except Exception as exc:  # noqa: BLE001
            if pcm_out:
                return bytes(pcm_out)
            if attempt == 0 and _is_ws_auth_error(exc) and _NLS_TOKEN_CACHE.invalidate(merged):
                continue
            log.warning("Aliyun NLS TTS error: %s", exc.__class__.__name__)
            return b""

        if pcm_out or not (retry_token and attempt == 0):
            return bytes(pcm_out)
    return b""


# ==================== 2. Tencent Cloud Real-Time ASR WSS v2 ====================

TENCENT_WS_HOST_PATH = "asr.cloud.tencent.com/asr/v2"
TENCENT_ERROR_CODES = {
    4001: "参数不合法",
    4002: "鉴权失败（SecretId/SecretKey/APPID 不匹配或时钟偏差）",
    4003: "语音识别服务未开通",
    4004: "资源包耗尽",
    4005: "账户欠费",
    4006: "并发超限",
    4007: "音频解码失败",
    4008: "超时未收到音频",
}


def parse_tencent_hotwords(raw: str, limit: int = 128) -> str:
    words: list[str] = []
    seen: set[str] = set()
    for token in re.split(r"[,，、\n;；]", str(raw or "")):
        w = token.strip()
        if w and w not in seen:
            seen.add(w)
            words.append(w)
    return ",".join(f"{w}|5" for w in words[:limit])


def sign_tencent_asr_url(
    appid: str,
    secret_id: str,
    secret_key: str,
    params: dict[str, Any],
    *,
    timestamp: int | None = None,
    expired: int | None = None,
    nonce: int | None = None,
    voice_id: str | None = None,
) -> tuple[str, str]:
    """Construct signed Tencent Cloud ASR WSS v2 URL (HMAC-SHA1 + Base64, zero SDK)."""
    ts = int(timestamp if timestamp is not None else time.time())
    exp = int(expired if expired is not None else ts + 900)
    n = int(nonce if nonce is not None else random.randint(1, 10**10 - 1))
    vid = voice_id or uuid.uuid4().hex
    query = dict(params)
    query.update({"secretid": secret_id, "timestamp": ts, "expired": exp, "nonce": n, "voice_id": vid})
    items = sorted(query.items())
    source = f"{TENCENT_WS_HOST_PATH}/{appid}?" + "&".join(f"{k}={v}" for k, v in items)
    digest = hmac.new(secret_key.encode("utf-8"), source.encode("utf-8"), hashlib.sha1)
    signature = base64.b64encode(digest.digest()).decode("ascii")
    url = f"wss://{TENCENT_WS_HOST_PATH}/{appid}?" + urllib.parse.urlencode(items + [("signature", signature)])
    return url, vid


async def transcribe_tencent_asr(pcm8: bytes, asr_cfg: dict[str, Any]) -> str:
    """Real Tencent Cloud Real-Time ASR over WSS v2 (8kHz s16le PCM)."""
    appid = str(asr_cfg.get("tencentAppId") or asr_cfg.get("tencentAsrAppid") or "").strip()
    secret_id = str(asr_cfg.get("tencentSecretId") or "").strip()
    secret_key = str(asr_cfg.get("tencentSecretKey") or "").strip()
    if not (appid and secret_id and secret_key) or not pcm8:
        return ""

    params: dict[str, Any] = {
        "engine_model_type": str(asr_cfg.get("tencentEngine") or "8k_zh_large"),
        "voice_format": 1,
        "input_sample_rate": PCM_RATE,
        "filter_empty_result": 0,
        "needvad": 0,
        "convert_num_mode": 1,
    }
    hotwords = parse_tencent_hotwords(str(asr_cfg.get("hotwords") or ""))
    if hotwords:
        params["hotword_list"] = hotwords

    url, _ = sign_tencent_asr_url(appid, secret_id, secret_key, params)
    final_parts: list[str] = []
    last_partial = ""

    try:
        async with websockets.connect(url, open_timeout=6.0, close_timeout=2.0, max_size=2**20) as ws:
            sent_audio_s = 0.0
            t0 = time.monotonic()
            for offset in range(0, len(pcm8), CHUNK_BYTES_160MS):
                chunk = pcm8[offset : offset + CHUNK_BYTES_160MS]
                await ws.send(chunk)
                sent_audio_s += len(chunk) / (PCM_RATE * 2)
                if sent_audio_s - (time.monotonic() - t0) > 2.0:
                    await asyncio.sleep(0.16)
            await ws.send('{"type":"end"}')

            deadline = time.monotonic() + 3.5
            while time.monotonic() < deadline:
                try:
                    raw = await asyncio.wait_for(ws.recv(), timeout=max(0.2, deadline - time.monotonic()))
                except asyncio.TimeoutError:
                    break
                if not isinstance(raw, str):
                    continue
                evt = json.loads(raw)
                code = int(evt.get("code") or 0)
                if code != 0:
                    log.warning("Tencent ASR error %d (%s): %s", code, TENCENT_ERROR_CODES.get(code, ""), evt.get("message"))
                    break
                res = evt.get("result") or {}
                txt = str(res.get("voice_text_str") or "").strip()
                if txt:
                    last_partial = txt
                    if res.get("slice_type") == 2:
                        final_parts.append(txt)
                if int(evt.get("final") or 0) == 1:
                    break
    except Exception as exc:  # noqa: BLE001
        partial_out = "".join(final_parts).strip() or last_partial
        if partial_out:
            return partial_out
        log.warning("Tencent ASR error: %s", exc.__class__.__name__)
        return ""

    return "".join(final_parts).strip() or last_partial


# ==================== 3. Qianwen DashScope Full-Duplex WS TTS Pool ====================

DEFAULT_QIANWEN_WS_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/inference"
DEFAULT_QIANWEN_HTTP_BASE = "https://dashscope.aliyuncs.com/api/v1"
DEFAULT_QIANWEN_SYSTEM_MODEL = "cosyvoice-v2"
DEFAULT_QIANWEN_VOICE = "longxiaochun"
POOL_IDLE_TTL_S = 45.0
POOL_MAX_LIFETIME_S = 180.0
POOL_MAX_PER_KEY = 2
POOL_MAX_TOTAL = 16


def canonical_qianwen_model_id(model: str) -> str:
    """Normalize qwen/cosyvoice model IDs to lowercase (matches aisip/app/qianwen.py production fix for 418)."""
    m = (model or "").strip()
    return m.lower() if re.match(r"^(qwen|cosyvoice)", m, re.IGNORECASE) else m


def derive_qianwen_http_base(base_url: str) -> str:
    """Derive DashScope / Qianwen HTTP API v1 base URL."""
    raw = (base_url or "").strip().rstrip("/")
    if not raw:
        return DEFAULT_QIANWEN_HTTP_BASE
    parsed = urllib.parse.urlparse(raw)
    scheme = parsed.scheme.lower()
    if scheme == "ws":
        scheme = "http"
    elif scheme == "wss":
        scheme = "https"
    if scheme not in ("http", "https") or not parsed.netloc:
        return DEFAULT_QIANWEN_HTTP_BASE
    return f"{scheme}://{parsed.netloc}/api/v1"


def derive_qianwen_customization_url(base_url: str) -> str:
    """Derive DashScope/Qianwen voice-enrollment REST URL from configured base URL."""
    return f"{derive_qianwen_http_base(base_url)}/services/audio/tts/customization"


def _sanitize_qianwen_prefix(raw: str) -> str:
    cleaned = re.sub(r"[^a-z0-9]", "", (raw or "").lower())
    if not cleaned:
        cleaned = "voice"
    if cleaned[0].isdigit():
        cleaned = "v" + cleaned
    return cleaned[:10]


async def enroll_qianwen_cosyvoice(
    tts_cfg: dict[str, Any],
    *,
    prefix: str,
    audio_url: str = "",
    ref_audio_bytes: bytes | None = None,
    ref_mime: str = "audio/wav",
    target_model: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> dict[str, Any]:
    """Enroll a cloned voice in Qianwen/DashScope via REST voice-enrollment API.

    Supports both Base64 Data URI (local uploaded audio, no public URL needed!) and public HTTP(S) URL.
    """
    api_key = str((tts_cfg or {}).get("qianwenApiKey") or "").strip()
    if not api_key:
        return {"enrolled": False, "providerStatus": "local_ref", "detail": "未配置千问 API Key，已保留本地参考样本"}

    clean_url = (audio_url or "").strip()
    if not clean_url and not ref_audio_bytes:
        return {"enrolled": False, "providerStatus": "local_ref", "detail": "未提供参考音频或公网 URL，已保留本地参考样本"}
    if clean_url and not await validate_outbound_url(clean_url, ("http", "https"), block_private=True, require_dns=True):
        return {"enrolled": False, "providerStatus": "failed", "detail": "参考音频 URL 必须为公网可访问的 HTTP(S) 地址（禁止内网/回环或无法解析的域名）"}

    endpoint = derive_qianwen_customization_url(str((tts_cfg or {}).get("qianwenBaseUrl") or ""))
    if not await validate_outbound_url(endpoint, ("http", "https")):
        return {"enrolled": False, "providerStatus": "failed", "detail": "千问复刻接口地址不合法"}

    model_name = canonical_qianwen_model_id(
        target_model or str((tts_cfg or {}).get("qianwenModel") or DEFAULT_QIANWEN_SYSTEM_MODEL)
    ) or DEFAULT_QIANWEN_SYSTEM_MODEL

    input_obj: dict[str, Any] = {
        "action": "create_voice",
        "target_model": model_name,
        "prefix": _sanitize_qianwen_prefix(prefix),
        "language_hints": ["zh"],
        "max_prompt_audio_length": 30.0,
        "enable_preprocess": True,
    }
    if clean_url:
        input_obj["url"] = clean_url
    elif ref_audio_bytes:
        mime = (ref_mime or "audio/wav").split(";")[0].strip() or "audio/wav"
        input_obj["audio"] = f"data:{mime};base64," + base64.b64encode(ref_audio_bytes).decode("ascii")

    body = {"model": "voice-enrollment", "input": input_obj}
    headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
    try:
        if http_client is not None:
            resp = await http_client.post(endpoint, headers=headers, json=body, timeout=30.0)
        else:
            async with httpx.AsyncClient(timeout=30.0, trust_env=False) as temp:
                resp = await temp.post(endpoint, headers=headers, json=body)
        if not resp.is_success:
            err_msg = ""
            with contextlib.suppress(Exception):
                err_data = resp.json() or {}
                err_msg = str(err_data.get("message") or err_data.get("code") or "")[:160]
            return {
                "enrolled": False,
                "providerStatus": "failed",
                "detail": f"千问复刻注册失败 (HTTP {resp.status_code}){': ' + err_msg if err_msg else ''}",
            }
        data = resp.json() or {}
        output = data.get("output") or {}
        voice_id = str(output.get("voice_id") or "").strip()
        if not voice_id:
            return {"enrolled": False, "providerStatus": "failed", "detail": "千问复刻接口未返回 voice_id"}
        return {
            "enrolled": True,
            "providerVoiceId": voice_id,
            "providerStatus": "ready",
            "detail": f"千问云端复刻注册成功（{voice_id}）",
        }
    except Exception as exc:  # noqa: BLE001
        log.warning("Qianwen CosyVoice enrollment error: %s", exc.__class__.__name__)
        return {
            "enrolled": False,
            "providerStatus": "failed",
            "detail": f"千问复刻请求异常: {exc.__class__.__name__}",
        }


async def synthesize_qianwen_http_wav(
    text: str,
    tts_cfg: dict[str, Any],
    voice_code: str = "",
    *,
    instruct: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> bytes:
    """Synthesize WAV via Qianwen HTTP SpeechSynthesizer (aligned with aisip/app/qianwen.py)."""
    api_key = str((tts_cfg or {}).get("qianwenApiKey") or "").strip()
    clean_text = (text or "").strip()
    if not (api_key and clean_text):
        return b""

    endpoint = f"{derive_qianwen_http_base(str((tts_cfg or {}).get('qianwenBaseUrl') or ''))}/services/audio/tts/SpeechSynthesizer"
    if not await validate_outbound_url(endpoint, ("http", "https")):
        raise RuntimeError("千问合成接口地址不合法")

    voice_id, model = resolve_qianwen_voice_and_model(tts_cfg, (voice_code or "").strip())
    model = canonical_qianwen_model_id(model) or DEFAULT_QIANWEN_SYSTEM_MODEL
    payload_input: dict[str, Any] = {
        "text": clean_text,
        "voice": voice_id,
        "format": "wav",
        "sample_rate": 24000,
    }
    if instruct:
        payload_input["instruction"] = instruct

    headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
    client_owned = http_client is None
    client = http_client or httpx.AsyncClient(timeout=httpx.Timeout(50.0, connect=5.0), trust_env=False)
    try:
        resp = await client.post(
            endpoint,
            headers=headers,
            json={"model": model, "input": payload_input},
            timeout=httpx.Timeout(50.0, connect=5.0),
        )
        if resp.status_code >= 400:
            err_msg = ""
            with contextlib.suppress(Exception):
                err_data = resp.json() or {}
                err_msg = str(err_data.get("message") or err_data.get("code") or "")[:180]
            raise RuntimeError(f"千问合成失败 (HTTP {resp.status_code}){': ' + err_msg if err_msg else ''}")
        try:
            body_json = resp.json() or {}
        except ValueError as exc:
            raise RuntimeError("千问合成接口返回非 JSON 响应") from exc
        audio_url = str((body_json.get("output") or {}).get("audio", {}).get("url") or "").strip()
        if not audio_url:
            raise RuntimeError("千问合成接口未返回音频下载地址")
        if not await validate_outbound_url(audio_url, ("http", "https"), block_private=True):
            raise RuntimeError("千问返回的音频下载地址不安全")
        wav_resp = await client.get(audio_url, timeout=httpx.Timeout(25.0, connect=5.0))
        wav_resp.raise_for_status()
        if len(wav_resp.content) < 44 or wav_resp.content[:4] != b"RIFF" or wav_resp.content[8:12] != b"WAVE":
            raise RuntimeError("千问下载的合成音频不是有效 WAV 文件")
        return wav_resp.content
    except RuntimeError:
        raise
    except httpx.HTTPError as exc:
        raise RuntimeError(f"千问合成网络异常：{exc.__class__.__name__}") from exc
    finally:
        if client_owned:
            await client.aclose()


def derive_qianwen_ws_url(base_url: str) -> str:
    """Convert https://host/api/v1 -> wss://host/api-ws/v1/inference (preserving already-normalized /api-ws/ URLs)."""
    base = (base_url or "").strip().rstrip("/")
    if not base:
        return DEFAULT_QIANWEN_WS_URL
    if base.startswith("http://"):
        base = "ws://" + base[len("http://") :]
    elif base.startswith("https://"):
        base = "wss://" + base[len("https://") :]
    if "/api-ws/" in base:
        return base
    if base.endswith("/api/v1"):
        base = base[: -len("/api/v1")]
    return base + "/api-ws/v1/inference"


def resolve_qianwen_voice_and_model(tts_cfg: dict[str, Any], voice_code: str = "") -> tuple[str, str]:
    """Select compatible DashScope CosyVoice (voice_id, model) pair.

    System voices (e.g. longxiaochun) MUST use cosyvoice-v2 (cosyvoice-v3 rejects system voices with 418).
    Cloned voices prefixed with cosyvoice-v3-plus- / cosyvoice-v3- / cosyvoice-v2- map to their matching model.
    """
    raw_voice = (voice_code or str(tts_cfg.get("defaultVoice") or "")).strip()
    # Filter out Aliyun NLS default voice name when routed to Qianwen
    if not raw_voice or raw_voice.lower() in ("xiaoyun", "xiaogang", "ruoxi", "siqi"):
        voice_id = DEFAULT_QIANWEN_VOICE
    else:
        voice_id = raw_voice

    configured_model = canonical_qianwen_model_id(
        str(tts_cfg.get("qianwenModel") or DEFAULT_QIANWEN_SYSTEM_MODEL)
    ) or DEFAULT_QIANWEN_SYSTEM_MODEL
    v_low = voice_id.lower()
    if v_low.startswith("cosyvoice-v3-plus-"):
        return voice_id, "cosyvoice-v3-plus"
    if v_low.startswith("cosyvoice-v3-"):
        return voice_id, "cosyvoice-v3"
    if v_low.startswith("cosyvoice-v2-"):
        return voice_id, "cosyvoice-v2"
    # System voice: always use cosyvoice-v2 when configured model is v3 family
    if configured_model.startswith("cosyvoice-v3"):
        return voice_id, DEFAULT_QIANWEN_SYSTEM_MODEL
    return voice_id, configured_model or DEFAULT_QIANWEN_SYSTEM_MODEL


@dataclass
class _PooledWs:
    ws: Any
    created_at: float
    released_at: float = 0.0


class QianwenTtsPool:
    """Bounded pooled DashScope CosyVoice full-duplex WS client (run-task -> continue-task -> finish-task)."""

    def __init__(self, max_total: int = POOL_MAX_TOTAL) -> None:
        self._idle: dict[tuple[str, str, str, str, int, float], list[_PooledWs]] = {}
        self._lock = asyncio.Lock()
        self._max_total = max(1, max_total)
        self._sem = asyncio.Semaphore(self._max_total)

    @staticmethod
    def _is_open(ws: Any) -> bool:
        st = getattr(ws, "state", None)
        name = getattr(st, "name", None)
        if name:
            return name == "OPEN"
        return bool(getattr(ws, "open", False))

    @staticmethod
    async def _drop(ws: Any) -> None:
        with contextlib.suppress(Exception):
            await ws.close()

    def _evict_expired_locked(self, now: float) -> list[Any]:
        stale: list[Any] = []
        for k in list(self._idle.keys()):
            alive: list[_PooledWs] = []
            for conn in self._idle[k]:
                if (now - conn.released_at <= POOL_IDLE_TTL_S
                        and now - conn.created_at <= POOL_MAX_LIFETIME_S
                        and self._is_open(conn.ws)):
                    alive.append(conn)
                else:
                    stale.append(conn.ws)
            if alive:
                self._idle[k] = alive
            else:
                self._idle.pop(k, None)
        return stale

    async def aclose(self) -> None:
        async with self._lock:
            conns = [c for bucket in self._idle.values() for c in bucket]
            self._idle.clear()
        for c in conns:
            await self._drop(c.ws)

    async def _take_idle(self, key: tuple[str, str, str, str, int, float]) -> _PooledWs | None:
        now = time.monotonic()
        chosen: _PooledWs | None = None
        async with self._lock:
            stale = self._evict_expired_locked(now)
            bucket = self._idle.get(key)
            if bucket:
                chosen = bucket.pop()
                if not bucket:
                    self._idle.pop(key, None)
        for ws in stale:
            await self._drop(ws)
        return chosen

    async def _give_back(self, key: tuple[str, str, str, str, int, float], conn: _PooledWs) -> None:
        now = time.monotonic()
        keep = False
        async with self._lock:
            stale = self._evict_expired_locked(now)
            total = sum(len(b) for b in self._idle.values())
            bucket = self._idle.setdefault(key, [])
            if (len(bucket) < POOL_MAX_PER_KEY
                    and total < self._max_total
                    and now - conn.created_at <= POOL_MAX_LIFETIME_S
                    and self._is_open(conn.ws)):
                conn.released_at = now
                bucket.append(conn)
                keep = True
            elif not bucket:
                self._idle.pop(key, None)
        for ws in stale:
            await self._drop(ws)
        if not keep:
            await self._drop(conn.ws)

    async def _run_task(self, ws: Any, *, model: str, voice_id: str, text: str, speed: float) -> bytes:
        task_id = uuid.uuid4().hex
        pcm_out = bytearray()
        run_msg = {
            "header": {"action": "run-task", "task_id": task_id, "streaming": "duplex"},
            "payload": {
                "task_group": "audio",
                "task": "tts",
                "function": "SpeechSynthesizer",
                "model": model,
                "parameters": {
                    "text_type": "PlainText",
                    "voice": voice_id,
                    "format": "pcm",
                    "sample_rate": PCM_RATE,
                    "volume": 50,
                    "rate": speed,
                    "pitch": 1.0,
                },
                "input": {},
            },
        }
        await ws.send(json.dumps(run_msg, ensure_ascii=False))

        deadline = time.monotonic() + 6.0
        started = False
        while time.monotonic() < deadline:
            raw = await asyncio.wait_for(ws.recv(), timeout=max(0.5, deadline - time.monotonic()))
            if isinstance(raw, str):
                evt = json.loads(raw)
                ev_name = (evt.get("header") or {}).get("event") or ""
                if ev_name == "task-started":
                    started = True
                    break
                if ev_name == "task-failed":
                    raise RuntimeError(f"Qianwen TTS task-failed: {(evt.get('header') or {}).get('error_message')}")
        if not started:
            raise RuntimeError("Qianwen TTS did not receive task-started")

        await ws.send(json.dumps({
            "header": {"action": "continue-task", "task_id": task_id, "streaming": "duplex"},
            "payload": {"input": {"text": text}},
        }, ensure_ascii=False))
        await ws.send(json.dumps({
            "header": {"action": "finish-task", "task_id": task_id, "streaming": "duplex"},
            "payload": {"input": {}},
        }, ensure_ascii=False))

        end_deadline = time.monotonic() + 15.0
        while time.monotonic() < end_deadline:
            raw = await asyncio.wait_for(ws.recv(), timeout=max(0.5, end_deadline - time.monotonic()))
            if isinstance(raw, (bytes, bytearray)):
                pcm_out.extend(raw)
            elif isinstance(raw, str):
                evt = json.loads(raw)
                ev_name = (evt.get("header") or {}).get("event") or ""
                if ev_name == "task-finished":
                    break
                if ev_name == "task-failed":
                    raise RuntimeError(f"Qianwen TTS task-failed: {(evt.get('header') or {}).get('error_message')}")
        return bytes(pcm_out)

    async def synthesize(self, text: str, tts_cfg: dict[str, Any], voice_code: str = "") -> bytes:
        api_key = str(tts_cfg.get("qianwenApiKey") or "").strip()
        if not api_key or not text.strip():
            return b""
        ws_url = derive_qianwen_ws_url(str(tts_cfg.get("qianwenBaseUrl") or ""))
        if not await validate_outbound_url(ws_url, ("ws", "wss")):
            log.warning("Blocked unsafe Qianwen TTS WS URL")
            return b""

        voice_id, model = resolve_qianwen_voice_and_model(tts_cfg, voice_code)
        speed = max(0.5, min(2.0, float(tts_cfg.get("speed") or 1.0)))
        key_hash = hashlib.sha256(api_key.encode("utf-8")).hexdigest()[:12]
        key = (ws_url, key_hash, model, voice_id, PCM_RATE, round(speed, 2))

        async with self._sem:
            pooled = await self._take_idle(key)
            if pooled is not None:
                try:
                    pcm = await self._run_task(pooled.ws, model=model, voice_id=voice_id, text=text.strip(), speed=speed)
                    await self._give_back(key, pooled)
                    return pcm
                except asyncio.CancelledError:
                    await self._drop(pooled.ws)
                    raise
                except Exception:
                    await self._drop(pooled.ws)

            ws: Any = None
            try:
                ws = await websockets.connect(
                    ws_url,
                    additional_headers={"Authorization": f"Bearer {api_key}"},
                    open_timeout=5.0,
                    close_timeout=2.0,
                )
                conn = _PooledWs(ws=ws, created_at=time.monotonic())
                pcm = await self._run_task(ws, model=model, voice_id=voice_id, text=text.strip(), speed=speed)
                await self._give_back(key, conn)
                return pcm
            except asyncio.CancelledError:
                if ws is not None:
                    await self._drop(ws)
                raise
            except Exception as exc:  # noqa: BLE001
                if ws is not None:
                    await self._drop(ws)
                log.warning("Qianwen DashScope TTS error: %s", exc.__class__.__name__)
                return b""
