"""S5 Real Media & AI Engine Adapters for AICall Python 3.13 Voice Runtime.

Provides:
1. Pure-numpy PCM/WAV helpers (8kHz 16-bit mono/stereo, RMS VAD, silence trimming, WAV encoding/decoding)
2. BgeSemanticClient: LAN/HTTP /v1/embeddings semantic rescue with circuit breaker & LRU index cache
3. LlmFallbackClient: OpenAI-compatible /chat/completions controlled fallback (strictly preserves main cursor)
4. Multi-provider ASR adapter (SenseVoice / FireRed HTTP + Aliyun/Tencent structured checks)
5. Multi-provider TTS adapter (Breeze / Qianwen DashScope + built-in clean PCM fallback for local dev)
"""
from __future__ import annotations

import hashlib
import io
import ipaddress
import logging
import math
import re
import socket
import time
import wave
from collections import OrderedDict
from typing import Any
from urllib.parse import urlparse

import httpx
import numpy as np

from .cloud_voice import (
    QianwenTtsPool,
    synthesize_aliyun_nls,
    synthesize_qianwen_http_wav,
    transcribe_aliyun_nls,
    transcribe_tencent_asr,
    validate_outbound_url,
)

log = logging.getLogger("aicall.media_engines")
_QIANWEN_POOL = QianwenTtsPool()


async def close_media_pools() -> None:
    await _QIANWEN_POOL.aclose()

PCM_RATE = 8000
FRAME_MS = 20
FRAME_SAMPLES = PCM_RATE * FRAME_MS // 1000  # 160 samples
FRAME_BYTES = FRAME_SAMPLES * 2              # 320 bytes (s16le mono)


# ==================== Audio & VAD Utilities (Py3.13 Pure NumPy) ====================

def pcm16_to_wav_bytes(pcm_bytes: bytes, sample_rate: int = PCM_RATE, channels: int = 1) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(channels)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(pcm_bytes)
    return buf.getvalue()


def wav_bytes_to_pcm16(wav_bytes: bytes, target_rate: int = PCM_RATE) -> bytes:
    """Decode WAV bytes to mono 16-bit little-endian PCM resampled to target_rate."""
    with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
        channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        rate = wf.getframerate()
        raw = wf.readframes(wf.getnframes())
    if sampwidth != 2 or not raw:
        return b""
    samples = np.frombuffer(raw, dtype="<i2").astype(np.float32)
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1)
    if rate != target_rate and samples.size > 1:
        new_len = max(1, int(round(samples.size * target_rate / rate)))
        old_idx = np.linspace(0.0, samples.size - 1, num=samples.size)
        new_idx = np.linspace(0.0, samples.size - 1, num=new_len)
        samples = np.interp(new_idx, old_idx, samples)
    return np.clip(samples, -32768, 32767).astype("<i2").tobytes()


def pcm16_rms(pcm_bytes: bytes) -> int:
    if not pcm_bytes or len(pcm_bytes) < 2:
        return 0
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    samples = np.frombuffer(pcm_bytes[:usable], dtype="<i2").astype(np.float64)
    if samples.size == 0:
        return 0
    return int(np.sqrt(np.mean(samples * samples)))


def trim_silence_pcm16(pcm_bytes: bytes, sample_rate: int = PCM_RATE, min_peak_rms: int = 150) -> bytes:
    """Trim leading/trailing silence by 20ms frames; returns empty bytes if peak RMS < min_peak_rms."""
    frame_bytes = (sample_rate * 2) // 50
    if len(pcm_bytes) < frame_bytes * 3:
        return pcm_bytes if pcm16_rms(pcm_bytes) >= min_peak_rms else b""
    levels = [
        pcm16_rms(pcm_bytes[i : i + frame_bytes])
        for i in range(0, len(pcm_bytes) - frame_bytes + 1, frame_bytes)
    ]
    peak = max(levels) if levels else 0
    if peak < min_peak_rms:
        return b""
    gate = max(40, peak // 20)
    first = next((i for i, v in enumerate(levels) if v > gate), 0)
    last = next((i for i in range(len(levels) - 1, -1, -1) if levels[i] > gate), len(levels) - 1)
    # Preserve 120ms (6 frames) leading/trailing padding so initial/final consonants are never clipped
    start = max(0, (first - 6) * frame_bytes)
    end = min(len(pcm_bytes), (last + 7) * frame_bytes)
    return pcm_bytes[start:end]


def synth_placeholder_pcm16(text: str, sample_rate: int = PCM_RATE, base_hz: float = 340.0) -> bytes:
    """Generate a gentle, deterministic speech-cadence PCM16 waveform when external TTS API is not configured.

    Ensures dual-track WAV call recordings and voice previews are always real, playable WAV files in offline/dev setups.
    """
    clean = (text or "").strip()
    dur_sec = min(4.5, max(0.75, len(clean) * 0.08))
    total_samples = int(sample_rate * dur_sec)
    t = np.arange(total_samples, dtype=np.float64) / sample_rate

    # Deterministic gentle harmonic cadence keyed by text hash so different turns sound distinct
    h = int(hashlib.sha256(clean.encode("utf-8")).hexdigest()[:6], 16)
    f0 = base_hz + (h % 90)
    syllable_hz = 4.2 + (h % 5) * 0.35
    envelope = 0.5 * (1.0 - np.cos(2.0 * np.pi * syllable_hz * t))
    fade = np.minimum(1.0, np.minimum(t / 0.04, (dur_sec - t) / 0.06))
    wave_sig = (
        0.55 * np.sin(2.0 * np.pi * f0 * t)
        + 0.25 * np.sin(2.0 * np.pi * (f0 * 1.5) * t)
        + 0.12 * np.sin(2.0 * np.pi * (f0 * 2.0) * t)
    )
    samples = np.clip(wave_sig * envelope * fade * 3800.0, -32768, 32767).astype("<i2")
    return samples.tobytes()


def _is_safe_http_url(raw_url: str) -> bool:
    parsed = urlparse((raw_url or "").strip())
    if parsed.scheme not in ("http", "https"):
        return False
    host = (parsed.hostname or "").strip().lower()
    if not host or host in ("0.0.0.0", "metadata.google.internal", "metadata"):
        return False
    try:
        ip = ipaddress.ip_address(host)
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
            ip = ip.ipv4_mapped
        if ip.is_link_local or ip.is_unspecified or ip.is_multicast:
            return False
    except ValueError:
        # Domain name: reject link-local/metadata resolved targets while keeping local LAN services allowed
        try:
            for info in socket.getaddrinfo(host, parsed.port or 80, proto=socket.IPPROTO_TCP):
                addr = ipaddress.ip_address(info[4][0])
                if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped:
                    addr = addr.ipv4_mapped
                if addr.is_link_local or addr.is_unspecified:
                    return False
        except OSError:
            pass
    return True


# ==================== BGE Vector Semantic Rescue ====================

class BgeSemanticClient:
    """Calls OpenAI-compatible /v1/embeddings on configured BGE server with circuit breaker & LRU cache."""

    CIRCUIT_FAILS = 5
    CIRCUIT_OPEN_S = 30.0
    MAX_CACHED_CANDIDATES = 256

    def __init__(self) -> None:
        self._fails = 0
        self._open_until = 0.0
        self._embed_cache: "OrderedDict[tuple[str, str], np.ndarray]" = OrderedDict()

    @property
    def circuit_open(self) -> bool:
        return time.monotonic() < self._open_until

    def status_snapshot(self, cfg: dict[str, Any]) -> dict[str, Any]:
        return {
            "enabled": bool(cfg.get("enabled")),
            "url": str(cfg.get("url") or ""),
            "circuitOpen": self.circuit_open,
            "consecutiveFails": self._fails,
            "cachedVectors": len(self._embed_cache),
        }

    async def match_best(
        self,
        query: str,
        candidates: list[dict[str, Any]],
        bge_cfg: dict[str, Any],
        http_client: httpx.AsyncClient | None = None,
    ) -> dict[str, Any] | None:
        """Return best semantic candidate if score >= directThreshold and margin >= configured margin."""
        if not bge_cfg or not bge_cfg.get("enabled"):
            return None
        url = str(bge_cfg.get("url") or "").rstrip("/")
        if not url or not _is_safe_http_url(url) or self.circuit_open:
            return None
        clean_q = (query or "").strip()
        if len(clean_q) < 4 or not candidates:
            return None

        direct_thr = float(bge_cfg.get("directThreshold") or 0.82)
        margin_thr = float(bge_cfg.get("margin") or 0.06)
        api_key = str(bge_cfg.get("apiKey") or "").strip()

        cand_texts = [str(c.get("anchorText") or "").strip() for c in candidates]
        missing_anchors = list(dict.fromkeys(
            a for a in cand_texts if a and (url, a) not in self._embed_cache
        ))
        texts_to_embed = [clean_q, *missing_anchors]

        vecs = await self._embed_texts(url, api_key, texts_to_embed, http_client)
        if not vecs or len(vecs) != len(texts_to_embed):
            return None

        q_vec = vecs[0]
        local_vecs: dict[str, np.ndarray] = {}
        for anchor, vec in zip(missing_anchors, vecs[1:]):
            local_vecs[anchor] = vec
            self._embed_cache[(url, anchor)] = vec
            self._embed_cache.move_to_end((url, anchor))

        scored: list[tuple[float, dict[str, Any]]] = []
        for c, anchor in zip(candidates, cand_texts):
            if not anchor:
                continue
            v = local_vecs.get(anchor)
            if v is None:
                v = self._embed_cache.get((url, anchor))
            if v is None or v.shape != q_vec.shape:
                continue
            denom = float(np.linalg.norm(q_vec) * np.linalg.norm(v))
            sim = float(np.dot(q_vec, v) / denom) if denom > 1e-9 else 0.0
            scored.append((sim, c))

        # Evict LRU entries ONLY AFTER scoring so freshly computed candidates are never self-evicted
        cap = max(self.MAX_CACHED_CANDIDATES, len(missing_anchors) + 32)
        while len(self._embed_cache) > cap:
            self._embed_cache.popitem(last=False)

        if not scored:
            return None
        scored.sort(key=lambda x: x[0], reverse=True)
        top1_score, top1_cand = scored[0]
        top2_score = scored[1][0] if len(scored) > 1 else 0.0
        if top1_score >= direct_thr and (top1_score - top2_score) >= margin_thr:
            return {**top1_cand, "score": round(top1_score, 4), "margin": round(top1_score - top2_score, 4)}
        return None

    async def _embed_texts(
        self,
        base_url: str,
        api_key: str,
        texts: list[str],
        http_client: httpx.AsyncClient | None,
    ) -> list[np.ndarray] | None:
        headers = {"Content-Type": "application/json"}
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"
        payload = {"model": "bge-base-zh-v1.5", "input": texts}
        try:
            if http_client is not None:
                resp = await http_client.post(f"{base_url}/v1/embeddings", headers=headers, json=payload, timeout=0.6)
            else:
                async with httpx.AsyncClient(timeout=0.6, trust_env=False) as temp:
                    resp = await temp.post(f"{base_url}/v1/embeddings", headers=headers, json=payload)
            if resp.status_code != 200:
                self._note_failure(f"HTTP {resp.status_code}")
                return None
            data = (resp.json() or {}).get("data") or []
            out = [np.asarray(item["embedding"], dtype=np.float32) for item in data if "embedding" in item]
            self._fails = 0
            return out
        except Exception as exc:  # noqa: BLE001
            self._note_failure(exc.__class__.__name__)
            return None

    def _note_failure(self, reason: str) -> None:
        self._fails += 1
        if self._fails >= self.CIRCUIT_FAILS:
            self._open_until = time.monotonic() + self.CIRCUIT_OPEN_S
            log.warning("BGE semantic client tripped circuit breaker (%s) for %.0fs", reason, self.CIRCUIT_OPEN_S)


# ==================== OpenAI-Compatible Controlled LLM Fallback ====================

class LlmFallbackClient:
    """Controlled spoken-style LLM responder used ONLY when deterministic graph + KB + BGE miss.

    Never alters main_resume_node_id or executes off-graph jumps.
    """

    async def generate_reply(
        self,
        *,
        user_text: str,
        current_node_name: str,
        current_node_aiword: str,
        script_name: str,
        llm_cfg: dict[str, Any],
        history: list[dict[str, str]] | None = None,
        http_client: httpx.AsyncClient | None = None,
    ) -> str | None:
        if not llm_cfg or not llm_cfg.get("enabled"):
            return None
        base_url = str(llm_cfg.get("baseUrl") or "").rstrip("/")
        api_key = str(llm_cfg.get("apiKey") or "").strip()
        model = str(llm_cfg.get("model") or "").strip()
        if not (base_url and api_key and model) or not _is_safe_http_url(base_url):
            return None

        timeout_s = min(10.0, max(1.5, float(llm_cfg.get("totalTimeoutSec") or 5.0)))
        sys_prompt = (
            f"你是企业智能语音外呼助手，当前话术「{script_name}」，当前流程节点「{current_node_name}」。"
            "请用自然口语化的中文在 1-2 句话内（不超过 45 字）简短回应客户问题，并温和引导回到当前主题；"
            "禁止编造未确认的价格承诺，不要输出任何 Markdown 或序号。"
        )
        messages: list[dict[str, str]] = [{"role": "system", "content": sys_prompt}]
        for turn in (history or [])[-6:]:
            role = "assistant" if turn.get("role") == "assistant" else "user"
            content = str(turn.get("content") or "").strip()
            if content:
                messages.append({"role": role, "content": content[:200]})
        user_prompt = f"当前主话术：{current_node_aiword}\n客户刚说：{user_text}\n请直接输出一句口语回复："
        messages.append({"role": "user", "content": user_prompt})
        body: dict[str, Any] = {
            "model": model,
            "messages": messages,
            "max_tokens": 96,
            "temperature": 0.3,
            "stream": False,
        }
        headers = {"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"}
        try:
            if http_client is not None:
                resp = await http_client.post(f"{base_url}/chat/completions", headers=headers, json=body, timeout=timeout_s)
            else:
                async with httpx.AsyncClient(timeout=timeout_s, trust_env=False) as temp:
                    resp = await temp.post(f"{base_url}/chat/completions", headers=headers, json=body)
            if resp.status_code != 200:
                log.warning("LLM fallback returned HTTP %d", resp.status_code)
                return None
            choices = (resp.json() or {}).get("choices") or []
            if not choices:
                return None
            content = str(((choices[0] or {}).get("message") or {}).get("content") or "").strip()
            # Strip any accidental reasoning tags or formatting
            content = re.sub(r"<think>.*?</think>", "", content, flags=re.DOTALL).strip()
            return content[:160] if content else None
        except Exception as exc:  # noqa: BLE001
            log.warning("LLM fallback failed: %s", exc.__class__.__name__)
            return None


# ==================== Multi-Provider ASR & TTS Adapters ====================

async def transcribe_pcm16(
    pcm_bytes: bytes,
    asr_cfg: dict[str, Any],
    http_client: httpx.AsyncClient | None = None,
) -> str:
    """Transcribe 8kHz s16le mono PCM via configured ASR backend (SenseVoice / FireRed / Aliyun NLS / Tencent WSS)."""
    trimmed = trim_silence_pcm16(pcm_bytes, PCM_RATE)
    if not trimmed:
        return ""
    provider = str((asr_cfg or {}).get("provider") or "aliyun").strip().lower()

    if provider in ("sensevoice", "firered"):
        url_key = "sensevoiceUrl" if provider == "sensevoice" else "fireredUrl"
        base_url = str((asr_cfg or {}).get(url_key) or "").rstrip("/")
        if not base_url or not _is_safe_http_url(base_url):
            return ""
        wav_bytes = pcm16_to_wav_bytes(trimmed, PCM_RATE, channels=1)
        lang = str((asr_cfg or {}).get("language") or "zh").strip() or "zh"
        try:
            files = {"file": ("utterance.wav", wav_bytes, "audio/wav")}
            data = {"language": lang}
            if http_client is not None:
                resp = await http_client.post(f"{base_url}/transcribe", files=files, data=data, timeout=4.0)
            else:
                async with httpx.AsyncClient(timeout=4.0, trust_env=False) as temp:
                    resp = await temp.post(f"{base_url}/transcribe", files=files, data=data)
            if resp.status_code == 200:
                payload = resp.json() or {}
                text = str(payload.get("text") or payload.get("transcript") or "").strip()
                # Drop punctuation-only hallucinations (e.g. "。" or "...")
                if not re.sub(r"[\s。，、！？,.!?;:：；·…\-_~`'\"]+", "", text):
                    return ""
                return text
        except Exception as exc:  # noqa: BLE001
            log.warning("ASR provider %s failed: %s", provider, exc.__class__.__name__)
            return ""
    if provider == "aliyun":
        return await transcribe_aliyun_nls(trimmed, asr_cfg or {}, http_client=http_client)
    if provider == "tencent":
        return await transcribe_tencent_asr(trimmed, asr_cfg or {})
    return ""


DEFAULT_CLONE_INSTRUCTION = "作为专业客服顾问在电话中与客户自然沟通，语气亲切平稳、语速适中、停顿自然。"


async def synthesize_breeze_clone_wav(
    text: str,
    ref_audio_bytes: bytes,
    tts_cfg: dict[str, Any],
    *,
    ref_filename: str = "ref.wav",
    ref_mime: str = "audio/wav",
    instruct: str = "",
    http_client: httpx.AsyncClient | None = None,
) -> bytes:
    """Real Breeze TTS 2 stateless voice cloning (aligned 1:1 with aisip/app/breeze.py).

    POST {breezeUrl}/api/clone?format=wav&save=false
    multipart files={"file": (ref_filename, ref_audio_bytes, ref_mime)},
              data={"text": text, "language": "zh", "instruct": instruct}
    Returns native 24kHz WAV bytes directly.
    """
    breeze_url = str((tts_cfg or {}).get("breezeUrl") or "").strip().rstrip("/")
    if not breeze_url:
        raise RuntimeError("未配置本地 Breeze 克隆服务地址（系统管理 → AI 引擎配置）")
    if not await validate_outbound_url(breeze_url, ("http", "https")):
        raise RuntimeError("本地 Breeze 服务地址不合法")
    if not ref_audio_bytes or len(ref_audio_bytes) < 64:
        raise RuntimeError("缺少有效的克隆参考样本音频，请先上传或录制参考音频")
    clean_text = (text or "").strip()
    if not clean_text:
        raise RuntimeError("合成文本为空")

    eff_instruct = instruct if instruct != "" else str((tts_cfg or {}).get("cloneInstruction") or DEFAULT_CLONE_INSTRUCTION).strip()
    timeout = httpx.Timeout(50.0, connect=5.0)
    client_owned = http_client is None
    client = http_client or httpx.AsyncClient(timeout=timeout, trust_env=False)
    last_err = ""
    try:
        for attempt in (1, 2):
            try:
                resp = await client.post(
                    f"{breeze_url}/api/clone",
                    params={"format": "wav", "save": "false"},
                    files={"file": (ref_filename or "ref.wav", ref_audio_bytes, ref_mime or "audio/wav")},
                    data={"text": clean_text, "language": "zh", "instruct": eff_instruct},
                    timeout=timeout,
                )
                if resp.status_code == 422:
                    detail = ""
                    try:
                        detail = str((resp.json() or {}).get("detail") or resp.text)[:200]
                    except ValueError:
                        detail = resp.text[:200]
                    raise RuntimeError(f"本地 Breeze 克隆服务拒绝请求 (HTTP 422)：{detail}")
                if resp.status_code >= 500 and attempt == 1:
                    last_err = f"本地 Breeze 服务异常 (HTTP {resp.status_code})"
                    continue
                if resp.status_code >= 400:
                    raise RuntimeError(f"本地 Breeze 克隆服务返回 HTTP {resp.status_code}")
                if len(resp.content) < 44 or resp.content[:4] != b"RIFF" or resp.content[8:12] != b"WAVE":
                    raise RuntimeError("本地 Breeze 服务未返回有效的 WAV 音频数据")
                return resp.content
            except RuntimeError:
                raise
            except httpx.TimeoutException as exc:
                raise RuntimeError(f"本地 Breeze 克隆合成超时 ({breeze_url})：{exc.__class__.__name__}") from exc
            except httpx.HTTPError as exc:
                last_err = f"无法连接本地 Breeze 服务 ({breeze_url})：{exc.__class__.__name__}"
                if attempt == 2:
                    break
        raise RuntimeError(last_err or "本地 Breeze 克隆合成失败")
    finally:
        if client_owned:
            await client.aclose()


def _has_aliyun_tts_creds(tts_cfg: dict[str, Any], asr_cfg: dict[str, Any] | None = None) -> bool:
    merged = {**(asr_cfg or {}), **(tts_cfg or {})}
    app_key = str(merged.get("aliyunAppKey") or "").strip()
    token = str(merged.get("aliyunNlsToken") or "").strip()
    ak = str(merged.get("aliyunAccessKeyId") or "").strip()
    sk = str(merged.get("aliyunAccessKeySecret") or "").strip()
    return bool(app_key and (token or (ak and sk)))


async def synthesize_script_wav(
    text: str,
    tts_cfg: dict[str, Any],
    *,
    voice_code: str = "",
    source: str = "tts",
    provider_engine: str = "",
    ref_audio: tuple[bytes, str, str] | None = None,
    http_client: httpx.AsyncClient | None = None,
    asr_cfg: dict[str, Any] | None = None,
) -> bytes:
    """Synthesize high-fidelity playable WAV for script utterances (TTS or voice cloning).

    Never silently fabricates fake 3s sine-wave placeholder tones when a real engine is configured and fails!
    """
    clean = (text or "").strip()
    if not clean:
        raise ValueError("话术文本为空，无法合成音频")

    cfg = tts_cfg or {}
    clone_engine_cfg = str(cfg.get("cloneEngine") or "").strip().lower()
    provider_cfg = str(cfg.get("provider") or "").strip().lower()
    breeze_url = str(cfg.get("breezeUrl") or "").strip().rstrip("/")
    qianwen_key = str(cfg.get("qianwenApiKey") or "").strip()
    has_aliyun = _has_aliyun_tts_creds(cfg, asr_cfg)

    if source == "clone":
        use_local_breeze = (
            provider_engine == "local"
            or clone_engine_cfg == "local"
            or (bool(breeze_url) and not qianwen_key)
        )
        if use_local_breeze:
            if not breeze_url:
                raise RuntimeError("未配置本地 Breeze 克隆服务地址（系统管理 → AI 引擎配置）")
            if ref_audio is None:
                raise RuntimeError("本地 Breeze 克隆需要该音色的参考样本音频，请先上传或录制参考音频")
            ref_bytes, ref_name, ref_mime = ref_audio
            return await synthesize_breeze_clone_wav(
                clean,
                ref_bytes,
                cfg,
                ref_filename=ref_name,
                ref_mime=ref_mime,
                http_client=http_client,
            )

        if qianwen_key:
            vc = (voice_code or "").strip()
            if not vc or vc.startswith("clone:"):
                raise RuntimeError("该克隆音色尚未完成千问云端复刻注册（无云端 voice_id），请重新上传样本以自动注册或绑定已有复刻 ID")
            try:
                wav_bytes = await synthesize_qianwen_http_wav(clean, cfg, vc, http_client=http_client)
                if wav_bytes:
                    return wav_bytes
            except RuntimeError as http_err:
                # Try WS pool if HTTP SpeechSynthesizer isn't enabled on this DashScope base URL
                pcm = await _QIANWEN_POOL.synthesize(clean, cfg, voice_code=vc)
                if pcm:
                    return pcm16_to_wav_bytes(pcm, PCM_RATE, channels=1)
                raise http_err
            pcm = await _QIANWEN_POOL.synthesize(clean, cfg, voice_code=vc)
            if pcm:
                return pcm16_to_wav_bytes(pcm, PCM_RATE, channels=1)
            raise RuntimeError("千问克隆合成未返回有效音频，请检查音色复刻状态与模型版本")

        # Pure offline dev/unit test fallback only when NO real clone engine is configured at all
        if not breeze_url and not qianwen_key and not has_aliyun:
            return pcm16_to_wav_bytes(synth_placeholder_pcm16(clean, sample_rate=PCM_RATE), PCM_RATE, channels=1)
        raise RuntimeError("未配置可用的克隆引擎（请在「AI 引擎配置」中配置本地 Breeze 地址或千问 API Key）")

    # Standard TTS mode
    errors: list[str] = []
    tts_order: list[str] = []
    for cand in (provider_cfg, "qianwen", "aliyun"):
        if cand in ("qianwen", "aliyun") and cand not in tts_order:
            tts_order.append(cand)

    attempted_real = False
    for eng in tts_order:
        if eng == "qianwen" and qianwen_key:
            attempted_real = True
            pcm = await _QIANWEN_POOL.synthesize(clean, cfg, voice_code=voice_code)
            if pcm:
                return pcm16_to_wav_bytes(pcm, PCM_RATE, channels=1)
            try:
                wav_bytes = await synthesize_qianwen_http_wav(clean, cfg, voice_code or "longxiaochun", http_client=http_client)
                if wav_bytes:
                    return wav_bytes
            except Exception as exc:  # noqa: BLE001
                errors.append(str(exc))
            else:
                errors.append("千问 TTS 未返回音频")
        elif eng == "aliyun" and has_aliyun:
            attempted_real = True
            pcm = await synthesize_aliyun_nls(clean, cfg, asr_cfg or {}, voice=voice_code, http_client=http_client)
            if pcm:
                return pcm16_to_wav_bytes(pcm, PCM_RATE, channels=1)
            errors.append("阿里云 NLS TTS 合成失败")

    if attempted_real:
        raise RuntimeError("语音合成失败：" + "；".join(errors or ["请检查 TTS 引擎配置与凭证"]))

    # Pure offline dev/unit-test fallback only when zero cloud TTS credentials exist
    return pcm16_to_wav_bytes(synth_placeholder_pcm16(clean, sample_rate=PCM_RATE), PCM_RATE, channels=1)


def _flag_on(cfg: dict[str, Any], key: str) -> bool:
    return str(cfg.get(key) or "").strip().lower() in ("1", "true", "yes", "on")


def tts_engine_status(
    tts_cfg: dict[str, Any] | None,
    asr_cfg: dict[str, Any] | None = None,
    voice_code: str = "",
) -> tuple[bool, str]:
    """Whether real speech can be synthesized for a call.

    The built-in placeholder is a soft tone, not speech, so a call that reaches a real person must never rely on it.
    Returns (available, engine name or the reason it is not).
    """
    tts = tts_cfg or {}
    if _flag_on(tts, "allowPlaceholderAudio"):
        return True, "placeholder"
    has_qianwen = bool(str(tts.get("qianwenApiKey") or "").strip())
    has_aliyun = any(str((cfg or {}).get("aliyunAppKey") or "").strip() for cfg in (tts, asr_cfg))
    if (voice_code or "").strip().lower().startswith("cosyvoice-"):
        if has_qianwen:
            return True, "qianwen"
        return False, f"克隆音色「{voice_code}」需要通义千问 API Key"
    if has_qianwen:
        return True, "qianwen"
    if has_aliyun:
        return True, "aliyun"
    return False, "阿里云语音合成 AppKey 与通义千问 API Key 均未填写"


_placeholder_warned_at = 0.0


async def synthesize_pcm16(
    text: str,
    tts_cfg: dict[str, Any],
    voice_code: str = "",
    http_client: httpx.AsyncClient | None = None,
    asr_cfg: dict[str, Any] | None = None,
    ref_audio: tuple[bytes, str, str] | None = None,
    strict: bool = False,
) -> bytes:
    """Synthesize spoken 8kHz s16le mono PCM via configured TTS priority chain, with local PCM fallback.

    `strict` is for calls that reach a real person: when no engine can speak, raise instead of playing the placeholder tone.
    """
    clean = (text or "").strip()
    if not clean:
        return b""

    cfg = tts_cfg or {}
    provider = str(cfg.get("provider") or "").strip().lower()
    clone_engine = str(cfg.get("cloneEngine") or "").strip().lower()
    vc_lower = (voice_code or "").strip().lower()
    # Route CosyVoice cloned voices directly to Qianwen first to avoid wasted Aliyun NLS failures
    candidates: tuple[str, ...]
    if vc_lower.startswith("cosyvoice-"):
        candidates = ("qianwen", clone_engine, provider, "aliyun", "local")
    else:
        candidates = (provider, clone_engine, "qianwen", "aliyun", "local")
    order: list[str] = []
    for candidate in candidates:
        if candidate in ("local", "qianwen", "aliyun") and candidate not in order:
            order.append(candidate)

    for eng in order:
        if eng == "local":
            breeze_url = str(cfg.get("breezeUrl") or "").rstrip("/")
            if breeze_url and ref_audio is not None and await validate_outbound_url(breeze_url, ("http", "https")):
                try:
                    ref_bytes, ref_name, ref_mime = ref_audio
                    wav_bytes = await synthesize_breeze_clone_wav(
                        clean,
                        ref_bytes,
                        cfg,
                        ref_filename=ref_name,
                        ref_mime=ref_mime,
                        http_client=http_client,
                    )
                    pcm = wav_bytes_to_pcm16(wav_bytes, PCM_RATE)
                    if pcm:
                        return pcm
                except Exception as exc:  # noqa: BLE001
                    log.warning("Local Breeze clone TTS failed (%s), falling back", exc)
        elif eng == "qianwen":
            if str(cfg.get("qianwenApiKey") or "").strip():
                pcm = await _QIANWEN_POOL.synthesize(clean, cfg, voice_code=voice_code)
                if pcm:
                    return pcm
                try:
                    wav_bytes = await synthesize_qianwen_http_wav(clean, cfg, voice_code, http_client=http_client)
                    pcm = wav_bytes_to_pcm16(wav_bytes, PCM_RATE)
                    if pcm:
                        return pcm
                except Exception as exc:  # noqa: BLE001
                    log.debug("Qianwen HTTP TTS fallback failed: %s", exc.__class__.__name__)
        elif eng == "aliyun":
            pcm = await synthesize_aliyun_nls(clean, cfg, asr_cfg or {}, voice=voice_code, http_client=http_client)
            if pcm:
                return pcm

    if strict and not _flag_on(cfg, "allowPlaceholderAudio"):
        raise RuntimeError("语音合成失败：TTS 引擎均不可用，已拒绝向真实通话播放占位音频")

    # Built-in pure-numpy PCM16 speech-cadence waveform fallback (always playable WAV in dev/offline)
    global _placeholder_warned_at
    now = time.monotonic()
    if now - _placeholder_warned_at > 60.0:
        _placeholder_warned_at = now
        log.warning(
            "No speech engine is configured (aliyunAppKey / qianwenApiKey empty): %d chars synthesized with the built-in placeholder tone",
            len(clean),
        )
    return synth_placeholder_pcm16(clean, sample_rate=PCM_RATE)
