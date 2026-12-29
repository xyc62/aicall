"""S5/Chitu-1109 Dual-Track WAV Recorder, Voice Preview Store & Bidirectional WS Media Gateway (/ws/media & /media/ingest).

Strictly aligned with Chitu audiows.py / forkd.py / aftee.py (11-09 production build):
  - Uplink (Chitu -> Runtime):
      meta JSON (uuid/call_id, stream_id, ext, line, peer, rate=8000, ch=2, left_channel/right_channel, resume, seq)
      -> binary 8kHz s16le PCM (mono or 2ch stereo interleaved)
      -> bye JSON (real hangup) OR unexpected disconnect (5s reconnect grace window for resume=true)
  - Downlink (Runtime -> Chitu):
      playAudio JSON: {"type":"playAudio","stream_id":...,"data":{"audioContentType":"raw","sampleRate":8000,"audioContent":"<b64>"}}
      with raw PCM >= 320B, segmented <= 6s, and interruptible inter-segment pacing (prevents FreeSWITCH uuid_displace mux overlap!)
      killAudio JSON: {"type":"killAudio","stream_id":...}
      hangup JSON: {"type":"hangup","stream_id":...} (tolerates error ack if gateway lacks hangup)
  - Uplink anti-echo: dynamic peer channel extraction (left_channel/right_channel) + half-duplex playback echo suppression
    with 400ms rolling head-buffer strong-level barge-in escape (matching aisip/app/media_ws.py).
"""
from __future__ import annotations

import asyncio
import base64
import contextlib
import hmac
import json
import logging
import os
import re
import threading
import time
import uuid
import wave
from collections import deque
from pathlib import Path
from typing import Any

import numpy as np
from fastapi import WebSocket, WebSocketDisconnect

from .media_engines import (
    PCM_RATE,
    pcm16_rms,
    pcm16_to_wav_bytes,
    synthesize_pcm16,
    synthesize_script_wav,
    transcribe_pcm16,
)

log = logging.getLogger("aicall.media_gateway")

SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
BASE_VAR_DIR = Path(__file__).resolve().parent.parent / "var"
RECORDINGS_DIR = BASE_VAR_DIR / "recordings"
VOICES_DIR = BASE_VAR_DIR / "voices"
VOICE_REFS_DIR = VOICES_DIR / "refs"
SCRIPT_AUDIO_DIR = BASE_VAR_DIR / "script_audio"
MAX_RECORDING_BYTES = 16 * 1024 * 1024   # 16 MB safety cap (~8 min stereo 8kHz)
MAX_SCRIPT_AUDIO_BYTES = 8 * 1024 * 1024 # 8 MB safety cap per script utterance
MAX_VOICE_REF_BYTES = 12 * 1024 * 1024   # 12 MB safety cap per clone reference audio
SCRIPT_AUDIO_EXT_MIME: dict[str, str] = {
    "wav": "audio/wav",
    "mp3": "audio/mpeg",
    "ogg": "audio/ogg",
    "webm": "audio/webm",
    "m4a": "audio/mp4",
}
FRAME_BYTES_20MS = PCM_RATE * 2 // 50    # 320 bytes (Chitu check_play_audio minimum!)
PLAY_CHUNK_BYTES = PCM_RATE * 2 * 6      # 6s chunks per playAudio frame (<= 10s Chitu spec)

# Half-duplex playback echo suppression & strong-level barge-in escape (aligned with aisip/app/media_ws.py)
ECHO_HANGOVER_S = 0.5
ESCAPE_LOUD_FACTOR = 2.0
ESCAPE_SUSTAIN_MS = 200.0
ESCAPE_MAX_S = 6.0
ESCAPE_REPLAY_BYTES = PCM_RATE * 2 * 400 // 1000  # 400ms rolling head buffer
ESCAPE_REARM_QUIET_MS = 400.0
ENDED_REFUSE_TTL_S = 120.0
DEFAULT_RECONNECT_GRACE_S = float(os.getenv("AICALL_WS_RECONNECT_GRACE_S", "5.0"))


def validate_safe_id(raw: str) -> str:
    s = (raw or "").strip()
    if not SAFE_ID_RE.match(s):
        raise ValueError(f"非法的资源标识: {raw!r}")
    return s


class CallAudioRecorder:
    """Thread-safe stereo 8kHz 16-bit PCM recorder (Left=Customer, Right=AI/Agent) with atomic WAV finalize."""

    def __init__(self, call_uuid: str, recordings_dir: Path = RECORDINGS_DIR) -> None:
        self.call_uuid = validate_safe_id(call_uuid)
        self._dir = recordings_dir
        self._frames = bytearray()
        self._finalized = False
        self._lock = threading.Lock()

    def current_ms(self) -> int:
        """Recording length so far in whole milliseconds (4 bytes per stereo frame: 2ch x 16-bit)."""
        with self._lock:
            return int((len(self._frames) // 4) * 1000 // PCM_RATE)

    def append_mono_turn(self, channel: str, pcm_bytes: bytes) -> tuple[int, int] | None:
        """Interleave a complete mono s16le turn into stereo with a 180ms pause between discrete turns.

        Returns ``(start_ms, end_ms)`` of the turn's own audio inside the recording (the trailing pause is
        excluded), or ``None`` when nothing was written.
        """
        if not pcm_bytes:
            return None
        pause = np.zeros((int(PCM_RATE * 0.18), 2), dtype="<i2").tobytes()
        with self._lock:
            if self._finalized:
                return None
            start_ms = (len(self._frames) // 4) * 1000 // PCM_RATE
            self._append_mono_locked(channel, pcm_bytes)
            end_ms = (len(self._frames) // 4) * 1000 // PCM_RATE
            if end_ms <= start_ms:
                # Nothing was actually written (e.g. a 1-byte input = half a sample): skip the pause too.
                return None
            if len(self._frames) + len(pause) <= MAX_RECORDING_BYTES:
                self._frames.extend(pause)
        return (start_ms, end_ms)

    def append_mono_stream(self, channel: str, pcm_bytes: bytes) -> tuple[int, int] | None:
        """Append continuous real-time mono s16le audio frames to stereo track WITHOUT injecting per-frame silence.

        Returns ``(start_ms, end_ms)`` of the appended audio inside the recording, or ``None`` when nothing was written.
        """
        if not pcm_bytes:
            return None
        with self._lock:
            if self._finalized:
                return None
            start_ms = (len(self._frames) // 4) * 1000 // PCM_RATE
            self._append_mono_locked(channel, pcm_bytes)
            end_ms = (len(self._frames) // 4) * 1000 // PCM_RATE
            if end_ms <= start_ms:
                return None
            return (start_ms, end_ms)

    def _append_mono_locked(self, channel: str, pcm_bytes: bytes) -> None:
        usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
        if usable <= 0:
            return
        mono = np.frombuffer(pcm_bytes[:usable], dtype="<i2")
        stereo = np.zeros((mono.size, 2), dtype="<i2")
        if channel == "customer":
            stereo[:, 0] = mono
        else:
            stereo[:, 1] = mono
        chunk = stereo.tobytes()
        if len(self._frames) + len(chunk) <= MAX_RECORDING_BYTES:
            self._frames.extend(chunk)

    def append_stereo_raw(self, stereo_pcm: bytes) -> None:
        if not stereo_pcm:
            return
        usable = len(stereo_pcm) - (len(stereo_pcm) % 4)
        if usable <= 0:
            return
        with self._lock:
            if self._finalized:
                return
            if len(self._frames) + usable <= MAX_RECORDING_BYTES:
                self._frames.extend(stereo_pcm[:usable])

    def finalize(self) -> str:
        """Atomically write stereo WAV file to disk and return internal path (/internal/v1/recordings/{uuid}.wav)."""
        with self._lock:
            if self._finalized:
                return f"/internal/v1/recordings/{self.call_uuid}.wav"
            self._finalized = True
            if not self._frames:
                self._frames.extend(bytes(int(PCM_RATE * 0.3) * 4))
            payload = bytes(self._frames)
            self._frames.clear()
        self._dir.mkdir(parents=True, exist_ok=True)
        out_path = self._dir / f"{self.call_uuid}.wav"
        tmp_path = self._dir / f"{self.call_uuid}.wav.tmp"
        try:
            with wave.open(str(tmp_path), "wb") as wf:
                wf.setnchannels(2)
                wf.setsampwidth(2)
                wf.setframerate(PCM_RATE)
                wf.writeframes(payload)
            os.replace(tmp_path, out_path)
        finally:
            with contextlib.suppress(OSError):
                if tmp_path.exists():
                    tmp_path.unlink()
        return f"/internal/v1/recordings/{self.call_uuid}.wav"


def get_recording_path(call_uuid: str, recordings_dir: Path = RECORDINGS_DIR) -> Path | None:
    safe = validate_safe_id(call_uuid)
    p = recordings_dir / f"{safe}.wav"
    return p if p.is_file() else None


def count_recordings(recordings_dir: Path = RECORDINGS_DIR) -> int:
    if not recordings_dir.is_dir():
        return 0
    return sum(1 for _ in recordings_dir.glob("*.wav"))


def cleanup_old_recordings(
    retention_days: int = 30,
    max_files: int = 2000,
    recordings_dir: Path = RECORDINGS_DIR,
    active_uuids: set[str] | None = None,
    retention_seconds: float | None = None,
) -> int:
    """Remove expired WAV recordings or those exceeding max_files cap (skipping active calls).

    Age is measured against ``retention_seconds`` when given (clamped to >= 1s), otherwise against
    ``retention_days`` so that the original day-based behaviour is kept untouched.
    """
    if not recordings_dir.is_dir():
        return 0
    protected = active_uuids or set()
    now = time.time()
    if retention_seconds is not None:
        cutoff = now - max(1.0, float(retention_seconds))
    else:
        cutoff = now - max(1, retention_days) * 86400.0
    removed = 0
    files: list[tuple[float, Path]] = []
    for p in recordings_dir.glob("*.wav"):
        if p.stem in protected:
            continue
        try:
            mtime = p.stat().st_mtime
        except OSError:
            continue
        if mtime < cutoff:
            with contextlib.suppress(OSError):
                p.unlink()
                removed += 1
        else:
            files.append((mtime, p))
    if len(files) > max_files:
        files.sort(key=lambda x: x[0])
        for _, p in files[: len(files) - max_files]:
            with contextlib.suppress(OSError):
                p.unlink()
                removed += 1
    return removed


async def generate_voice_preview_wav(
    voice_id: str,
    sample_text: str,
    tts_cfg: dict[str, Any],
    voice_code: str = "",
    http_client: Any = None,
    asr_cfg: dict[str, Any] | None = None,
    voices_dir: Path | None = None,
) -> Path:
    safe_id = validate_safe_id(voice_id)
    target_dir = voices_dir or VOICES_DIR
    ref_audio: tuple[bytes, str, str] | None = None
    ref_found = get_voice_reference_audio(safe_id, voices_dir=target_dir)
    if ref_found is not None:
        ref_path, ref_mime = ref_found
        with contextlib.suppress(OSError):
            ref_bytes = await asyncio.to_thread(ref_path.read_bytes)
            ref_audio = (ref_bytes, ref_path.name, ref_mime)
    pcm = await synthesize_pcm16(
        sample_text,
        tts_cfg,
        voice_code=voice_code,
        http_client=http_client,
        asr_cfg=asr_cfg,
        ref_audio=ref_audio,
    )
    wav_bytes = pcm16_to_wav_bytes(pcm, PCM_RATE, channels=1)

    def _write_preview() -> Path:
        with _get_voice_lock(safe_id):
            target_dir.mkdir(parents=True, exist_ok=True)
            out = target_dir / f"{safe_id}.wav"
            tmp = target_dir / f".{safe_id}.{uuid.uuid4().hex[:8]}.tmp"
            try:
                tmp.write_bytes(wav_bytes)
                os.replace(tmp, out)
            finally:
                with contextlib.suppress(OSError):
                    if tmp.exists():
                        tmp.unlink()
            return out

    return await asyncio.to_thread(_write_preview)


def get_voice_preview_path(voice_id: str, voices_dir: Path | None = None) -> Path | None:
    safe = validate_safe_id(voice_id)
    target_dir = voices_dir or VOICES_DIR
    p = target_dir / f"{safe}.wav"
    return p if p.is_file() else None


_VOICE_LOCKS_GUARD = threading.Lock()
_VOICE_LOCKS: dict[str, threading.Lock] = {}


def _get_voice_lock(voice_id: str) -> threading.Lock:
    with _VOICE_LOCKS_GUARD:
        if len(_VOICE_LOCKS) > 512:
            for k in [k for k, v in _VOICE_LOCKS.items() if not v.locked()]:
                _VOICE_LOCKS.pop(k, None)
        return _VOICE_LOCKS.setdefault(voice_id, threading.Lock())


def _measure_wav_duration_sec(raw_bytes: bytes) -> float:
    import io as _io

    try:
        with wave.open(_io.BytesIO(raw_bytes), "rb") as wf:
            rate = wf.getframerate()
            frames = wf.getnframes()
            if rate > 0 and frames > 0:
                return round(frames / float(rate), 1)
    except Exception:  # noqa: BLE001
        pass
    return 0.0


def save_voice_reference_audio(
    voice_id: str,
    raw_bytes: bytes,
    ext: str,
    *,
    mime_type: str = "",
    duration_sec: float = 0.0,
    voices_dir: Path | None = None,
) -> dict[str, Any]:
    if not raw_bytes or len(raw_bytes) < 64:
        raise ValueError("参考音频内容为空或过短")
    if len(raw_bytes) > MAX_VOICE_REF_BYTES:
        raise ValueError("克隆参考音频不能超过 12MB")
    safe_id = validate_safe_id(voice_id)
    safe_ext = _normalize_audio_ext(ext, mime_type)
    _validate_audio_magic(raw_bytes, safe_ext)

    base = voices_dir or VOICES_DIR
    refs_dir = base / "refs"
    measured = _measure_wav_duration_sec(raw_bytes) if safe_ext == "wav" else 0.0
    speech_sec = measured if measured > 0 else round(max(0.0, float(duration_sec or 0.0)), 1)

    with _get_voice_lock(safe_id):
        refs_dir.mkdir(parents=True, exist_ok=True)
        for old_ext in SCRIPT_AUDIO_EXT_MIME:
            old_p = refs_dir / f"ref_{safe_id}.{old_ext}"
            if old_p.is_file():
                with contextlib.suppress(OSError):
                    old_p.unlink()
        # Invalidate stale synthesized preview so immediate playback reflects newly uploaded reference
        stale_preview = base / f"{safe_id}.wav"
        if stale_preview.is_file():
            with contextlib.suppress(OSError):
                stale_preview.unlink()

        uniq = uuid.uuid4().hex[:8]
        target = refs_dir / f"ref_{safe_id}.{safe_ext}"
        tmp = refs_dir / f".ref_{safe_id}.{uniq}.tmp"
        meta_p = refs_dir / f"ref_{safe_id}.meta.json"
        meta_tmp = refs_dir / f".ref_{safe_id}.meta.{uniq}.tmp"
        try:
            tmp.write_bytes(raw_bytes)
            os.replace(tmp, target)

            meta = {
                "voiceId": safe_id,
                "ext": safe_ext,
                "contentType": SCRIPT_AUDIO_EXT_MIME[safe_ext],
                "sizeBytes": len(raw_bytes),
                "speechSeconds": speech_sec,
                "refAudioPath": f"/internal/v1/voices/{safe_id}/reference",
                "updatedAt": int(time.time() * 1000),
            }
            meta_tmp.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
            os.replace(meta_tmp, meta_p)
            return meta
        finally:
            for leftover in (tmp, meta_tmp):
                with contextlib.suppress(OSError):
                    if leftover.exists():
                        leftover.unlink()


def get_voice_reference_audio(voice_id: str, voices_dir: Path | None = None) -> tuple[Path, str] | None:
    safe_id = validate_safe_id(voice_id)
    refs_dir = (voices_dir or VOICES_DIR) / "refs"
    if not refs_dir.is_dir():
        return None
    # Honor active ext recorded in meta.json first (avoids Windows file-lock shadow if an older ext couldn't unlink)
    meta_p = refs_dir / f"ref_{safe_id}.meta.json"
    if meta_p.is_file():
        with contextlib.suppress(Exception):
            meta = json.loads(meta_p.read_text(encoding="utf-8"))
            ext = str(meta.get("ext") or "").lower()
            if ext in SCRIPT_AUDIO_EXT_MIME:
                p = refs_dir / f"ref_{safe_id}.{ext}"
                if p.is_file():
                    return p, SCRIPT_AUDIO_EXT_MIME[ext]
    for ext, mime in SCRIPT_AUDIO_EXT_MIME.items():
        p = refs_dir / f"ref_{safe_id}.{ext}"
        if p.is_file():
            return p, mime
    return None


def delete_voice_assets(voice_id: str, voices_dir: Path | None = None) -> bool:
    safe_id = validate_safe_id(voice_id)
    base = voices_dir or VOICES_DIR
    refs_dir = base / "refs"
    removed = False
    with _get_voice_lock(safe_id):
        preview = base / f"{safe_id}.wav"
        if preview.is_file():
            with contextlib.suppress(OSError):
                preview.unlink()
                removed = True
        if refs_dir.is_dir():
            for ext in SCRIPT_AUDIO_EXT_MIME:
                p = refs_dir / f"ref_{safe_id}.{ext}"
                if p.is_file():
                    with contextlib.suppress(OSError):
                        p.unlink()
                        removed = True
            meta_p = refs_dir / f"ref_{safe_id}.meta.json"
            if meta_p.is_file():
                with contextlib.suppress(OSError):
                    meta_p.unlink()
    return removed


# ==================== Per-Script Utterance Audio Store (Record / TTS / Clone) ====================

_SCRIPT_AUDIO_LOCKS_GUARD = threading.Lock()
_SCRIPT_AUDIO_LOCKS: dict[str, threading.Lock] = {}


def _get_script_audio_lock(script_id: str, item_key: str) -> threading.Lock:
    lk = f"{script_id}:{item_key}"
    with _SCRIPT_AUDIO_LOCKS_GUARD:
        if len(_SCRIPT_AUDIO_LOCKS) > 1024:
            # Prune unlocked entries to bound lock map memory
            for k in [k for k, v in _SCRIPT_AUDIO_LOCKS.items() if not v.locked()]:
                _SCRIPT_AUDIO_LOCKS.pop(k, None)
        return _SCRIPT_AUDIO_LOCKS.setdefault(lk, threading.Lock())


def _script_audio_folder(script_id: str, base_dir: Path | None = None) -> Path:
    safe_sid = validate_safe_id(str(script_id))
    return (base_dir or SCRIPT_AUDIO_DIR) / f"s{safe_sid}"


def _normalize_audio_ext(ext: str, mime_type: str = "") -> str:
    clean = (ext or "").strip().lower().lstrip(".")
    if clean in SCRIPT_AUDIO_EXT_MIME:
        return clean
    mt = (mime_type or "").split(";")[0].strip().lower()
    for k, v in SCRIPT_AUDIO_EXT_MIME.items():
        if mt == v or (k == "wav" and mt in ("audio/x-wav", "audio/wave")) or (k == "m4a" and mt in ("audio/x-m4a", "audio/aac")):
            return k
    raise ValueError("不支持的音频格式（仅支持 WAV / MP3 / OGG / WebM / M4A）")


def _validate_audio_magic(raw_bytes: bytes, ext: str) -> None:
    if ext == "wav":
        if len(raw_bytes) <= 44 or raw_bytes[:4] != b"RIFF" or raw_bytes[8:12] != b"WAVE":
            raise ValueError("WAV 文件头校验失败或音频内容为空")
    elif ext == "mp3":
        is_id3 = raw_bytes[:3] == b"ID3"
        is_frame = len(raw_bytes) >= 2 and raw_bytes[0] == 0xFF and (raw_bytes[1] & 0xE0) == 0xE0
        if not (is_id3 or is_frame):
            raise ValueError("MP3 文件头校验失败")
    elif ext == "ogg":
        if raw_bytes[:4] != b"OggS":
            raise ValueError("OGG 文件头校验失败")
    elif ext == "webm":
        if raw_bytes[:4] != b"\x1a\x45\xdf\xa3":
            raise ValueError("WebM 文件头校验失败")
    elif ext == "m4a":
        if len(raw_bytes) < 12 or raw_bytes[4:8] != b"ftyp":
            raise ValueError("M4A 文件头校验失败")


def _delete_item_files(folder: Path, safe_key: str) -> bool:
    removed = False
    if not folder.is_dir():
        return False
    for ext in SCRIPT_AUDIO_EXT_MIME:
        p = folder / f"{safe_key}.{ext}"
        if p.is_file():
            with contextlib.suppress(OSError):
                p.unlink()
                removed = True
    meta_p = folder / f"{safe_key}.meta.json"
    if meta_p.is_file():
        with contextlib.suppress(OSError):
            meta_p.unlink()
    return removed


def list_script_audio(script_id: str, base_dir: Path | None = None) -> dict[str, dict[str, Any]]:
    folder = _script_audio_folder(script_id, base_dir)
    if not folder.is_dir():
        return {}
    items: dict[str, dict[str, Any]] = {}
    for p in list(folder.iterdir()):
        try:
            if not p.is_file():
                continue
            name = p.name
            if name.startswith(".") or name.endswith(".meta.json") or name.endswith(".tmp"):
                continue
            ext = p.suffix.lstrip(".").lower()
            if ext not in SCRIPT_AUDIO_EXT_MIME:
                continue
            key = p.stem
            if not SAFE_ID_RE.match(key):
                continue
            st = p.stat()
            if st.st_size <= 0:
                continue
        except OSError:
            continue
        meta: dict[str, Any] = {}
        meta_p = folder / f"{key}.meta.json"
        if meta_p.is_file():
            with contextlib.suppress(Exception):
                meta = json.loads(meta_p.read_text(encoding="utf-8"))
        items[key] = {
            "key": key,
            "exists": True,
            "ext": ext,
            "contentType": SCRIPT_AUDIO_EXT_MIME[ext],
            "sizeBytes": st.st_size,
            "source": str(meta.get("source") or "record"),
            "voiceCode": str(meta.get("voiceCode") or ""),
            "durationMs": int(meta.get("durationMs") or 0),
            "updatedAt": int(meta.get("updatedAt") or int(st.st_mtime * 1000)),
        }
    return items


def get_script_audio_file(script_id: str, item_key: str, base_dir: Path | None = None) -> tuple[Path, str] | None:
    folder = _script_audio_folder(script_id, base_dir)
    safe_key = validate_safe_id(item_key)
    if not folder.is_dir():
        return None
    for ext, mime in SCRIPT_AUDIO_EXT_MIME.items():
        p = folder / f"{safe_key}.{ext}"
        try:
            if p.is_file() and p.stat().st_size > 0:
                return p, mime
        except OSError:
            continue
    return None


def save_script_audio_bytes(
    script_id: str,
    item_key: str,
    raw_bytes: bytes,
    ext: str = "wav",
    *,
    mime_type: str = "",
    source: str = "record",
    voice_code: str = "",
    duration_ms: int = 0,
    base_dir: Path | None = None,
) -> dict[str, Any]:
    if not raw_bytes or len(raw_bytes) < 32:
        raise ValueError("音频内容为空或过短")
    if len(raw_bytes) > MAX_SCRIPT_AUDIO_BYTES:
        raise ValueError("单条话术音频大小不能超过 8MB")
    folder = _script_audio_folder(script_id, base_dir)
    safe_key = validate_safe_id(item_key)
    safe_ext = _normalize_audio_ext(ext, mime_type)
    _validate_audio_magic(raw_bytes, safe_ext)

    with _get_script_audio_lock(str(script_id), safe_key):
        folder.mkdir(parents=True, exist_ok=True)
        _delete_item_files(folder, safe_key)

        uniq = uuid.uuid4().hex[:8]
        target = folder / f"{safe_key}.{safe_ext}"
        tmp = folder / f".{safe_key}.{uniq}.tmp"
        tmp.write_bytes(raw_bytes)
        os.replace(tmp, target)

        now_ms = int(time.time() * 1000)
        meta = {
            "key": safe_key,
            "exists": True,
            "ext": safe_ext,
            "contentType": SCRIPT_AUDIO_EXT_MIME[safe_ext],
            "sizeBytes": len(raw_bytes),
            "source": source if source in ("record", "tts", "clone") else "record",
            "voiceCode": (voice_code or "")[:64],
            "durationMs": max(0, int(duration_ms)),
            "updatedAt": now_ms,
        }
        meta_p = folder / f"{safe_key}.meta.json"
        meta_tmp = folder / f".{safe_key}.meta.{uniq}.tmp"
        meta_tmp.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
        os.replace(meta_tmp, meta_p)
        return meta


async def synthesize_script_audio(
    script_id: str,
    item_key: str,
    text: str,
    tts_cfg: dict[str, Any],
    *,
    voice_code: str = "",
    source: str = "tts",
    voice_profile_id: str = "",
    provider_engine: str = "",
    http_client: Any = None,
    asr_cfg: dict[str, Any] | None = None,
    base_dir: Path | None = None,
    voices_dir: Path | None = None,
) -> dict[str, Any]:
    validate_safe_id(str(script_id))
    validate_safe_id(item_key)
    clean_text = (text or "").strip()
    if not clean_text:
        raise ValueError("话术文本为空，无法合成音频")

    ref_audio: tuple[bytes, str, str] | None = None
    if source == "clone" and voice_profile_id:
        ref_found = get_voice_reference_audio(str(voice_profile_id), voices_dir=voices_dir)
        if ref_found is not None:
            ref_path, ref_mime = ref_found
            ref_bytes = await asyncio.to_thread(ref_path.read_bytes)
            ref_audio = (ref_bytes, ref_path.name, ref_mime)

    wav_bytes = await synthesize_script_wav(
        clean_text[:500],
        tts_cfg,
        voice_code=voice_code,
        source=source,
        provider_engine=(provider_engine or "").strip().lower(),
        ref_audio=ref_audio,
        http_client=http_client,
        asr_cfg=asr_cfg,
    )
    dur_sec = _measure_wav_duration_sec(wav_bytes)
    dur_ms = int(round(dur_sec * 1000)) if dur_sec > 0 else 0
    return await asyncio.to_thread(
        save_script_audio_bytes,
        script_id,
        item_key,
        wav_bytes,
        "wav",
        source=source,
        voice_code=voice_code,
        duration_ms=dur_ms,
        base_dir=base_dir,
    )


def delete_script_audio(script_id: str, item_key: str, base_dir: Path | None = None) -> bool:
    folder = _script_audio_folder(script_id, base_dir)
    safe_key = validate_safe_id(item_key)
    with _get_script_audio_lock(str(script_id), safe_key):
        return _delete_item_files(folder, safe_key)


# ==================== Bidirectional WS Audio Gateway (/ws/media & /media/ingest) ====================

def _extract_ws_token(ws: WebSocket) -> str:
    auth = (ws.headers.get("authorization") or "").strip()
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    if auth.lower().startswith("bearer_"):
        return auth[7:].strip()
    if auth:
        return auth
    return (ws.query_params.get("token") or "").strip()


def resolve_peer_channel_index(meta: dict[str, Any]) -> int:
    """Resolve customer (peer) channel index in 2ch interleaved PCM from Chitu meta left_channel/right_channel."""
    left = str(meta.get("left_channel") or meta.get("left") or "").strip().lower()
    right = str(meta.get("right_channel") or meta.get("right") or "").strip().lower()
    if right == "peer" and left != "peer":
        return 1
    return 0


def build_chitu_play_audio_frame(pcm_chunk: bytes, stream_id: str) -> dict[str, Any]:
    """Build exact Chitu audiows.py:704 playAudio JSON frame (nested data + raw PCM >= 320B)."""
    if len(pcm_chunk) < FRAME_BYTES_20MS:
        pcm_chunk = pcm_chunk + bytes(FRAME_BYTES_20MS - len(pcm_chunk))
    frame: dict[str, Any] = {
        "type": "playAudio",
        "data": {
            "audioContentType": "raw",
            "sampleRate": PCM_RATE,
            "audioContent": base64.b64encode(pcm_chunk).decode("ascii"),
        },
    }
    if stream_id:
        frame["stream_id"] = stream_id
    return frame


async def _send_ws_json(ws: WebSocket, send_lock: asyncio.Lock, payload: dict[str, Any]) -> None:
    async with send_lock:
        await ws.send_text(json.dumps(payload, ensure_ascii=False))


async def _send_play_audio_paced(
    ws: WebSocket,
    send_lock: asyncio.Lock,
    pcm_bytes: bytes,
    stream_id: str,
    *,
    stop_event: asyncio.Event,
    tx_state: dict[str, Any],
    playback_state: dict[str, float],
    pacing_enabled: bool = True,
    wait_tail: bool = False,
) -> float:
    """Push 8kHz s16le mono PCM to Chitu audiows as nested playAudio JSON frames with interruptible inter-segment pacing.

    Chitu forkd.py uses `uuid_displace ... mux` (overlay, NOT a queue). Sending multiple chunks without
    pacing causes simultaneous audio overlap. Chunk #1 sends immediately; chunk #2+ waits until the prior
    chunk's playback watermark, waking immediately if interrupted by killAudio (tx_state['gen'] bump) or stop_event.
    """
    if not pcm_bytes:
        return 0.0
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    if usable <= 0:
        return 0.0
    pcm_bytes = pcm_bytes[:usable]
    total_dur = len(pcm_bytes) / float(PCM_RATE * 2)
    gen = tx_state["gen"]
    pace_event: asyncio.Event = tx_state["pace_event"]

    now = time.monotonic()
    playback_state["start"] = now
    playback_state["dur"] = total_dur
    play_until = now

    for idx, offset in enumerate(range(0, len(pcm_bytes), PLAY_CHUNK_BYTES)):
        if stop_event.is_set() or tx_state["gen"] != gen:
            break
        chunk = pcm_bytes[offset : offset + PLAY_CHUNK_BYTES]
        if len(chunk) < FRAME_BYTES_20MS:
            chunk = chunk + bytes(FRAME_BYTES_20MS - len(chunk))
        chunk_dur = len(chunk) / float(PCM_RATE * 2)

        if idx > 0 and pacing_enabled:
            wait_s = play_until - time.monotonic()
            if wait_s > 0.0:
                pace_event.clear()
                with contextlib.suppress(asyncio.TimeoutError):
                    await asyncio.wait_for(pace_event.wait(), timeout=wait_s)
                if stop_event.is_set() or tx_state["gen"] != gen:
                    break

        frame = build_chitu_play_audio_frame(chunk, stream_id)
        payload_text = json.dumps(frame, ensure_ascii=False)
        async with send_lock:
            if stop_event.is_set() or tx_state["gen"] != gen:
                break
            await ws.send_text(payload_text)
            sent_now = time.monotonic()
            play_until = max(sent_now, play_until) + chunk_dur
            tx_state["play_until"] = play_until

    if wait_tail and pacing_enabled and not stop_event.is_set() and tx_state["gen"] == gen:
        tail_wait = min(8.0, max(0.0, play_until - time.monotonic()))
        if tail_wait > 0.0:
            pace_event.clear()
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(pace_event.wait(), timeout=tail_wait)

    return total_dur


async def handle_ws_media_connection(
    ws: WebSocket,
    *,
    state: Any,
    call_executor: Any,
    expected_token: str,
    http_client: Any = None,
    inbound_resolver: Any = None,
    reconnect_grace_s: float = DEFAULT_RECONNECT_GRACE_S,
) -> None:
    """Non-blocking bidirectional WebSocket media endpoint aligned with Chitu audiows.py 11-09."""
    token = _extract_ws_token(ws)
    if not expected_token or not hmac.compare_digest(token.encode("utf-8"), expected_token.encode("utf-8")):
        await ws.close(code=4401, reason="Unauthorized media token")
        return

    await ws.accept()
    send_lock = asyncio.Lock()
    call_uuid = ""
    raw_call_id = ""
    stream_id = ""
    conn_marker = object()
    channels = 1
    peer_ch_idx = 0
    saw_bye = False
    call_ended_by_ai = False
    superseded = False

    asr_buf = bytearray()
    leftover_byte = b""
    max_asr_bytes = PCM_RATE * 2 * 15  # Cap continuous speech segment at 15s
    speech_active = False
    silence_ms = 0.0
    onset_ai_speaking = False
    onset_playback_pct = 100
    onset_started_at = 0.0

    asr_cfg = state.configs.get("asr") or {}
    vad_thr = int(asr_cfg.get("vadEnergyThreshold") or 420)
    vad_silence_ms = float(asr_cfg.get("vadSilenceMs") or 650)
    echo_suppression_enabled = bool(asr_cfg.get("echoSuppressionEnabled", True))
    escape_loud_factor = float(asr_cfg.get("escapeLoudFactor") or ESCAPE_LOUD_FACTOR)
    vad_preroll: deque[tuple[bytes, tuple[int, int] | None]] = deque(maxlen=12)  # 240ms pre-roll ring buffer (pcm, span in the recording)
    # Span of the customer utterance being collected, as offsets in the call recording
    utterance_start_ms: int | None = None
    utterance_end_ms: int | None = None

    # Half-duplex echo suppression + strong-level barge-in escape state
    esc_replay: deque[tuple[bytes, tuple[int, int] | None]] = deque()
    esc_replay_bytes = 0
    esc_loud_ms = 0.0
    esc_quiet_ms = 0.0
    escape_armed = True
    escape_state = {"until": 0.0}

    # Resume seq deduplication state
    skip_bytes_remaining = 0

    playback_state = {"start": 0.0, "dur": 0.0}
    tx_state: dict[str, Any] = {"gen": 0, "pace_event": asyncio.Event(), "play_until": 0.0}
    utterance_queue: asyncio.Queue[tuple[bytes, bool, int, bool, int | None, str, tuple[int, int] | None]] = asyncio.Queue(maxsize=4)
    stop_event = asyncio.Event()
    worker_task: asyncio.Task | None = None
    tx_task: asyncio.Task | None = None

    # Runtime-scoped tracking maps (attached cleanly to state without requiring state.py schema changes)
    pending_disconnects: dict[str, asyncio.Task] = getattr(state, "_ws_pending_disconnects", None)
    if pending_disconnects is None:
        pending_disconnects = {}
        setattr(state, "_ws_pending_disconnects", pending_disconnects)
    rx_ledger: dict[str, tuple[float, int]] = getattr(state, "_ws_rx_ledger", None)
    if rx_ledger is None:
        rx_ledger = {}
        setattr(state, "_ws_rx_ledger", rx_ledger)
    ended_ids: dict[str, float] = getattr(state, "_ws_ended_ids", None)
    if ended_ids is None:
        ended_ids = {}
        setattr(state, "_ws_ended_ids", ended_ids)

    def _prune_ledgers() -> None:
        now_m = time.monotonic()
        for k in [k for k, (ts, _) in rx_ledger.items() if now_m - ts > 300.0]:
            rx_ledger.pop(k, None)
        for k in [k for k, ts in ended_ids.items() if now_m - ts > ENDED_REFUSE_TTL_S]:
            ended_ids.pop(k, None)

    def _current_playback_status() -> tuple[bool, int]:
        dur = playback_state["dur"]
        if dur <= 0.0:
            return False, 100
        elapsed = time.monotonic() - playback_state["start"]
        if elapsed >= dur:
            return False, 100
        pct = max(0, min(100, int((elapsed / dur) * 100)))
        return True, pct

    def _is_in_raw_playback_window() -> bool:
        if not echo_suppression_enabled:
            return False
        now_m = time.monotonic()
        play_until = max(
            tx_state["play_until"],
            playback_state["start"] + playback_state["dur"] if playback_state["dur"] > 0 else 0.0,
        )
        return now_m < play_until + ECHO_HANGOVER_S

    def _cancel_current_tx() -> None:
        tx_state["gen"] += 1
        tx_state["pace_event"].set()
        tx_state["play_until"] = time.monotonic()
        playback_state["dur"] = 0.0

    async def _stop_tx_audio() -> None:
        nonlocal tx_task
        if tx_task is not None and not tx_task.done():
            _cancel_current_tx()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await tx_task
        tx_task = None

    def _predates_line(started_at: float) -> bool:
        return started_at > 0.0 and playback_state["start"] > 0.0 and started_at < playback_state["start"]

    def _first_span(frames: deque[tuple[bytes, tuple[int, int] | None]], fallback: tuple[int, int] | None) -> tuple[int, int] | None:
        """Span of the first frame that made it into the recording among buffered head frames, else the current one."""
        for _pcm, span in frames:
            if span:
                return span
        return fallback

    def _track_frame_span(frame_span: tuple[int, int] | None) -> None:
        """The current frame's audio was added to the utterance being collected: grow the utterance's span."""
        nonlocal utterance_start_ms, utterance_end_ms
        if frame_span is None:
            return
        if utterance_start_ms is None:
            utterance_start_ms = frame_span[0]
        utterance_end_ms = frame_span[1]

    def _enqueue_utterance(
        pcm_data: bytes,
        ai_speaking: bool,
        playback_pct: int,
        started_at: float,
        u_start_ms: int | None,
        u_end_ms: int | None,
    ) -> None:
        nonlocal utterance_start_ms, utterance_end_ms
        if utterance_queue.full():
            with contextlib.suppress(asyncio.QueueEmpty):
                utterance_queue.get_nowait()
        epoch_fn = getattr(call_executor, "current_turn_epoch", None)
        turn_epoch = epoch_fn(call_uuid) if callable(epoch_fn) else None
        utt_id = f"ws-{uuid.uuid4().hex[:12]}"
        pre_line = _predates_line(started_at)
        span = _span_of(u_start_ms, u_end_ms)
        with contextlib.suppress(asyncio.QueueFull):
            utterance_queue.put_nowait((pcm_data, ai_speaking, playback_pct, pre_line, turn_epoch, utt_id, span))
        utterance_start_ms = None
        utterance_end_ms = None

    async def _start_tx_audio(pcm_bytes: bytes) -> None:
        nonlocal tx_task
        await _stop_tx_audio()
        escape_state["until"] = 0.0
        tx_task = asyncio.create_task(
            _send_play_audio_paced(
                ws,
                send_lock,
                pcm_bytes,
                stream_id,
                stop_event=stop_event,
                tx_state=tx_state,
                playback_state=playback_state,
            )
        )

    async def _utterance_worker() -> None:
        """Runs ASR + 7-Guard DialogueEngine + TTS off the receive loop so ping/PCM frames never stall."""
        nonlocal call_ended_by_ai
        while not stop_event.is_set():
            try:
                utterance_pcm, ai_speaking, playback_pct, pre_line, turn_epoch, utterance_id, u_span = await asyncio.wait_for(
                    utterance_queue.get(), timeout=0.5
                )
            except asyncio.TimeoutError:
                continue
            try:
                text = await transcribe_pcm16(utterance_pcm, state.configs.get("asr") or {}, http_client=http_client)
                if not text or stop_event.is_set():
                    continue
                if ai_speaking and pre_line:
                    await _stop_tx_audio()
                    with contextlib.suppress(Exception):
                        await _send_ws_json(ws, send_lock, {"type": "killAudio", "stream_id": stream_id})
                    ai_speaking = False
                res = await call_executor.control_call(
                    call_uuid,
                    "customer_say",
                    text,
                    record_customer_tts=False,
                    ai_speaking=ai_speaking,
                    playback_progress_pct=playback_pct,
                    client_epoch=turn_epoch,
                    utterance_id=utterance_id,
                    audio_start_ms=u_span[0] if u_span else None,
                    audio_end_ms=u_span[1] if u_span else None,
                )
                if res.get("mutedByHandover") or stop_event.is_set():
                    continue
                trace = (res.get("engineResult") or {}).get("decisionTrace") or {}
                if trace.get("dropped"):
                    # Guard 3 blocked barge-in while AI keeps speaking -> immediately re-enable echo suppression
                    escape_state["until"] = 0.0
                if ai_speaking and not trace.get("dropped"):
                    await _stop_tx_audio()
                    with contextlib.suppress(Exception):
                        await _send_ws_json(ws, send_lock, {"type": "killAudio", "stream_id": stream_id})
                reply_pcm = res.get("_replyPcm") or b""
                ended = bool((res.get("engineResult") or {}).get("callEnded"))
                if reply_pcm and not stop_event.is_set():
                    if ended:
                        # Stop any lingering playback task before sending terminal goodbye chunks
                        await _stop_tx_audio()
                        await _send_play_audio_paced(
                            ws,
                            send_lock,
                            reply_pcm,
                            stream_id,
                            stop_event=stop_event,
                            tx_state=tx_state,
                            playback_state=playback_state,
                            wait_tail=bool(os.getenv("AICALL_WS_WAIT_GOODBYE_TAIL", "1") != "0"),
                        )
                    else:
                        await _start_tx_audio(reply_pcm)
                if ended:
                    call_ended_by_ai = True
                    ended_ids[call_uuid] = time.monotonic()
                    if raw_call_id:
                        ended_ids[raw_call_id] = time.monotonic()
                    # Emit hangup (for future Chitu support; Chitu 11-09 without hangup simply ignores or returns error)
                    with contextlib.suppress(Exception):
                        await _send_ws_json(ws, send_lock, {"type": "hangup", "stream_id": stream_id})
                    stop_event.set()
                    return
            except KeyError:
                continue
            except Exception as exc:  # noqa: BLE001
                log.warning("WS media utterance worker error (%s): %s", call_uuid, exc.__class__.__name__)

    try:
        _prune_ledgers()
        # 1. Require initial meta handshake frame (supports Chitu v1.0 uuid and v2.2 call_id)
        raw_first = await asyncio.wait_for(ws.receive_text(), timeout=10.0)
        meta = json.loads(raw_first)
        if not isinstance(meta, dict) or meta.get("type") not in ("meta", "start"):
            await ws.close(code=4400, reason="Expected initial meta frame")
            return

        raw_call_id = str(meta.get("call_id") or meta.get("uuid") or meta.get("callUuid") or "").strip()
        if not raw_call_id or not SAFE_ID_RE.match(raw_call_id):
            await ws.close(code=4400, reason="Invalid call_id/uuid in meta")
            return

        # Refuse post-hangup reconnect storms for recently ended calls
        if raw_call_id in ended_ids:
            await ws.close(code=4404, reason="Call already ended")
            return

        ext_val = str(meta.get("ext") or meta.get("line") or "").strip()
        peer_val = str(meta.get("peer") or meta.get("peer_number") or "").strip()
        is_meta_resume = bool(meta.get("resume"))

        call_uuid = call_executor.resolve_call_uuid(raw_call_id)
        if call_uuid in ended_ids:
            await ws.close(code=4404, reason="Call already ended")
            return

        if not call_executor.has_call(call_uuid) and inbound_resolver is not None:
            resolved_id = await inbound_resolver(raw_call_id, ext_val, peer_val)
            if resolved_id:
                call_uuid = resolved_id

        if not call_executor.has_call(call_uuid):
            await ws.close(code=4404, reason="Call session not found or rejected")
            return

        # Persist Chitu WS meta.call_id as authoritative external_call_id so Java control plane & 6.20 recording sync match it
        if raw_call_id and raw_call_id != call_uuid:
            call_executor.bind_external_alias(call_uuid, raw_call_id, prefer_primary=True)

        # Cancel any pending unexpected-disconnect grace timer for this call (Chitu aftee.py resume reconnect!)
        pending_disc = pending_disconnects.pop(call_uuid, None)
        resumed_from_grace = False
        if pending_disc is not None and not pending_disc.done():
            pending_disc.cancel()
            resumed_from_grace = True

        stream_id = str(meta.get("stream_id") or meta.get("uuid") or raw_call_id)
        channels = 2 if int(meta.get("ch") or 1) >= 2 else 1
        peer_ch_idx = resolve_peer_channel_index(meta) if channels == 2 else 0

        # Atomically register new stream entry BEFORE awaiting prev_ws.close() so grace timers never see a gap
        prev = state.active_media_streams.get(call_uuid)
        is_reconnect = is_meta_resume or resumed_from_grace or (prev is not None and prev.get("_owner") is not conn_marker)
        stream_entry: dict[str, Any] = {
            "callUuid": call_uuid,
            "externalCallId": raw_call_id,
            "streamId": stream_id,
            "ext": ext_val,
            "peer": peer_val,
            "channels": channels,
            "peerChannelIndex": peer_ch_idx,
            "connectedAt": time.time(),
            "_owner": conn_marker,
            "_stop_event": stop_event,
            "_ws": ws,
            "_superseded": False,
        }
        state.active_media_streams[call_uuid] = stream_entry

        if prev is not None and prev.get("_owner") is not conn_marker:
            prev["_superseded"] = True
            prev_stop = prev.get("_stop_event")
            if prev_stop is not None:
                prev_stop.set()
            prev_ws = prev.get("_ws")
            if prev_ws is not None:
                with contextlib.suppress(Exception):
                    await prev_ws.close(code=1000, reason="Superseded by reconnect")

        if is_reconnect:
            has_seq = "seq" in meta and meta.get("seq") is not None
            _, prev_bytes = rx_ledger.get(call_uuid, (0.0, 0))
            if has_seq and prev_bytes > 0:
                seq = max(0, int(meta.get("seq") or 0))
                prev_frames = prev_bytes // FRAME_BYTES_20MS
                dup_frames = max(0, prev_frames - seq)
                skip_bytes_remaining = dup_frames * FRAME_BYTES_20MS

        await _send_ws_json(ws, send_lock, {
            "type": "media_ack",
            "call_id": call_uuid,
            "stream_id": stream_id,
            "peer_channel": peer_ch_idx,
            "resumed": is_reconnect,
        })

        async def _deliver_opening_and_notify() -> None:
            try:
                opening_pcm = await call_executor.wait_opening_pcm(call_uuid, timeout=6.0)
                if stop_event.is_set():
                    return
                if opening_pcm and not is_reconnect:
                    await _start_tx_audio(opening_pcm)
                if not stop_event.is_set():
                    await call_executor.mark_media_connected(call_uuid)
            except Exception as exc:  # noqa: BLE001
                log.warning("WS opening delivery error (%s): %s", call_uuid, exc.__class__.__name__)

        opening_task = asyncio.create_task(_deliver_opening_and_notify())
        worker_task = asyncio.create_task(_utterance_worker())
        stop_waiter = asyncio.create_task(stop_event.wait())

        # 2. Non-blocking receive loop: races ws.receive() against stop_event
        try:
            while not stop_event.is_set():
                recv_task = asyncio.create_task(ws.receive())
                done, _ = await asyncio.wait({recv_task, stop_waiter}, return_when=asyncio.FIRST_COMPLETED)
                if stop_waiter in done:
                    if not recv_task.done():
                        recv_task.cancel()
                        with contextlib.suppress(asyncio.CancelledError, Exception):
                            await recv_task
                    break
                msg = recv_task.result()
                if msg.get("type") == "websocket.disconnect":
                    break
                if msg.get("text") is not None:
                    try:
                        ctrl = json.loads(msg["text"])
                    except json.JSONDecodeError:
                        continue
                    if not isinstance(ctrl, dict):
                        continue
                    ctype = str(ctrl.get("type") or "").lower()
                    if ctype == "bye":
                        saw_bye = True
                        now_m = time.monotonic()
                        ended_ids[call_uuid] = now_m
                        if raw_call_id:
                            ended_ids[raw_call_id] = now_m
                        break
                    if ctype == "ping":
                        await _send_ws_json(ws, send_lock, {"type": "pong", "ts": int(time.time() * 1000)})
                    elif ctype == "error":
                        # Chitu audiows may return error JSON for unsupported commands (e.g. hangup); log & ignore
                        log.debug("WS media peer notice (%s): %s", call_uuid, str(ctrl.get("message") or ctrl.get("error") or "")[:120])
                    continue

                raw_bytes = msg.get("bytes")
                if not raw_bytes:
                    continue

                if leftover_byte:
                    raw_bytes = leftover_byte + raw_bytes
                    leftover_byte = b""

                align = 4 if channels == 2 else 2
                rem = len(raw_bytes) % align
                if rem:
                    leftover_byte = raw_bytes[-rem:]
                    raw_bytes = raw_bytes[:-rem]
                if not raw_bytes:
                    continue

                if channels == 2:
                    stereo_arr = np.frombuffer(raw_bytes, dtype="<i2").reshape(-1, 2)
                    customer_pcm = stereo_arr[:, peer_ch_idx].tobytes()
                else:
                    customer_pcm = raw_bytes

                # Resume seq duplicate-frame drop
                if skip_bytes_remaining > 0:
                    drop_n = min(skip_bytes_remaining, len(customer_pcm) - (len(customer_pcm) % 2))
                    skip_bytes_remaining -= drop_n
                    customer_pcm = customer_pcm[drop_n:]
                    if not customer_pcm:
                        continue

                _, prev_rx_b = rx_ledger.get(call_uuid, (0.0, 0))
                rx_ledger[call_uuid] = (time.monotonic(), prev_rx_b + len(customer_pcm))

                frame_span = call_executor.append_uplink_pcm(call_uuid, customer_pcm)
                rms = pcm16_rms(customer_pcm)
                frame_dur_ms = len(customer_pcm) / 16.0  # 8kHz * 2 bytes/sample = 16 bytes/ms

                # Half-duplex echo suppression & strong-level barge-in escape ONLY during playback window
                in_raw_playback = _is_in_raw_playback_window()
                if not in_raw_playback:
                    if esc_replay:
                        esc_replay.clear()
                        esc_replay_bytes = 0
                    esc_loud_ms = 0.0
                    esc_quiet_ms = 0.0
                    escape_armed = True
                else:
                    now_m = time.monotonic()
                    if now_m >= escape_state["until"]:
                        if rms >= vad_thr * escape_loud_factor:
                            esc_quiet_ms = 0.0
                            if escape_armed:
                                esc_loud_ms += frame_dur_ms
                                if esc_loud_ms >= ESCAPE_SUSTAIN_MS:
                                    escape_armed = False
                                    escape_state["until"] = now_m + ESCAPE_MAX_S
                                    # Prepend ONLY prior buffered head frames (current frame enters VAD below)
                                    if esc_replay and not speech_active:
                                        speech_active = True
                                        onset_ai_speaking, onset_playback_pct = _current_playback_status()
                                        onset_started_at = now_m
                                        head_span = _first_span(esc_replay, frame_span)
                                        if head_span:
                                            utterance_start_ms = head_span[0]
                                            utterance_end_ms = head_span[1]
                                        for head, _span in esc_replay:
                                            asr_buf.extend(head[: max(0, max_asr_bytes - len(asr_buf))])
                                        esc_replay.clear()
                                        esc_replay_bytes = 0
                        else:
                            esc_loud_ms = 0.0
                            esc_quiet_ms += frame_dur_ms
                            if esc_quiet_ms >= ESCAPE_REARM_QUIET_MS:
                                escape_armed = True

                        if now_m >= escape_state["until"]:
                            # Still suppressed by echo window: keep rolling 400ms head buffer and skip VAD
                            esc_replay.append((customer_pcm, frame_span))
                            esc_replay_bytes += len(customer_pcm)
                            while esc_replay_bytes > ESCAPE_REPLAY_BYTES and esc_replay:
                                old, _span = esc_replay.popleft()
                                esc_replay_bytes -= len(old)
                            continue

                if rms >= vad_thr:
                    if not speech_active:
                        speech_active = True
                        onset_ai_speaking, onset_playback_pct = _current_playback_status()
                        onset_started_at = time.monotonic()
                        if vad_preroll:
                            head_span = _first_span(vad_preroll, frame_span)
                            if head_span:
                                utterance_start_ms = head_span[0]
                                utterance_end_ms = head_span[1]
                            for pre, _span in vad_preroll:
                                asr_buf.extend(pre[: max(0, max_asr_bytes - len(asr_buf))])
                            vad_preroll.clear()
                    silence_ms = 0.0
                    asr_buf.extend(customer_pcm[: max(0, max_asr_bytes - len(asr_buf))])
                    _track_frame_span(frame_span)
                    if len(asr_buf) >= max_asr_bytes:
                        _enqueue_utterance(bytes(asr_buf), onset_ai_speaking, onset_playback_pct, onset_started_at,
                                            utterance_start_ms, utterance_end_ms)
                        asr_buf.clear()
                        speech_active = False
                        silence_ms = 0.0
                        onset_started_at = 0.0
                elif speech_active:
                    asr_buf.extend(customer_pcm[: max(0, max_asr_bytes - len(asr_buf))])
                    _track_frame_span(frame_span)
                    silence_ms += frame_dur_ms
                    if silence_ms >= vad_silence_ms or len(asr_buf) >= max_asr_bytes:
                        _enqueue_utterance(bytes(asr_buf), onset_ai_speaking, onset_playback_pct, onset_started_at,
                                            utterance_start_ms, utterance_end_ms)
                        asr_buf.clear()
                        speech_active = False
                        silence_ms = 0.0
                        onset_started_at = 0.0
                else:
                    vad_preroll.append((customer_pcm, frame_span))
        finally:
            if not opening_task.done():
                opening_task.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await opening_task
            if not stop_waiter.done():
                stop_waiter.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await stop_waiter
    except (WebSocketDisconnect, asyncio.TimeoutError):
        pass
    except Exception as exc:  # noqa: BLE001
        log.warning("WS media stream error (%s): %s", call_uuid, exc.__class__.__name__)
    finally:
        stop_event.set()
        _cancel_current_tx()
        if tx_task is not None and not tx_task.done():
            tx_task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await tx_task
        if worker_task is not None and not worker_task.done():
            worker_task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await worker_task
        with contextlib.suppress(Exception):
            await ws.close(code=1000)

        if call_uuid:
            cur_entry = state.active_media_streams.get(call_uuid)
            if cur_entry and cur_entry.get("_owner") is conn_marker:
                superseded = bool(cur_entry.get("_superseded"))
                state.active_media_streams.pop(call_uuid, None)
                if not superseded and not call_ended_by_ai:
                    if saw_bye or reconnect_grace_s <= 0.0:
                        ended_ids[call_uuid] = time.monotonic()
                        if raw_call_id:
                            ended_ids[raw_call_id] = time.monotonic()
                        with contextlib.suppress(Exception):
                            await call_executor.control_call(call_uuid, "hangup", notify_ended=True, end_reason="媒体流正常挂机")
                    else:
                        # Unexpected WS drop: give Chitu aftee.py a grace window to reconnect with resume=true
                        target_cid = call_uuid
                        target_raw = raw_call_id

                        old_pending = pending_disconnects.pop(target_cid, None)
                        if old_pending is not None and not old_pending.done():
                            old_pending.cancel()

                        async def _delayed_disconnect_hangup() -> None:
                            this_task = asyncio.current_task()
                            try:
                                await asyncio.sleep(reconnect_grace_s)
                                if target_cid not in state.active_media_streams:
                                    ended_ids[target_cid] = time.monotonic()
                                    if target_raw:
                                        ended_ids[target_raw] = time.monotonic()
                                    with contextlib.suppress(Exception):
                                        await call_executor.control_call(
                                            target_cid, "hangup", notify_ended=True, end_reason="媒体流异常断开超时挂机"
                                        )
                            finally:
                                if pending_disconnects.get(target_cid) is this_task:
                                    pending_disconnects.pop(target_cid, None)

                        pending_disconnects[target_cid] = asyncio.create_task(_delayed_disconnect_hangup())
