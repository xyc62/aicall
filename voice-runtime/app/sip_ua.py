"""Python 3.13-native SIP/UDP User Agent + pure-NumPy G.711 (PCMU/PCMA) 20ms RTP engine for AICall voice-runtime.

Ported and streamlined from proven aisip/app/sip.py production logic:
  - Pure-NumPy ITU-T G.711 u-law / A-law LUT codecs (zero `audioop` dependency on Python 3.13)
  - RFC 3261 SIP/UDP REGISTER with 401/407 Digest MD5 auth (supports both qop="auth" & classic RFC 2617),
    3-strike auth circuit-breaker, Via received/rport NAT tracking, 60s NAT keepalive refresh & graceful Expires:0 unregister
  - OPTIONS keepalive 200 OK, inbound INVITE + re-INVITE + 486 busy, outbound INVITE + 401/407 auth + 180/183 + 200/ACK,
    CANCEL/BYE teardown, and Windows Proactor-safe UDP abort() + bind retry
  - 20ms-paced G.711 RTP sender with barge-in flush & mute, plus uplink RMS VAD + ASR bridge into LiveCallExecutor
"""
from __future__ import annotations

import asyncio
import contextlib
import errno
import hashlib
import logging
import os
import random
import re
import secrets
import socket
import struct
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Awaitable, Callable

import numpy as np

from .media_engines import PCM_RATE, pcm16_rms, transcribe_pcm16

log = logging.getLogger("aicall.sip_ua")

SIP_ALLOW_METHODS = "INVITE, ACK, BYE, CANCEL, OPTIONS, REGISTER"
PJSIP_COMPAT_HEADERS = {
    "Allow": "PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, MESSAGE, OPTIONS",
    "Supported": "replaces, 100rel, timer, norefersub",
    "Session-Expires": "1800",
    "Min-SE": "90",
}
RTP_PACKET_SAMPLES = 160       # 20ms @ 8kHz
RTP_PACKET_INTERVAL = 0.020    # 20ms
MAX_RTP_QUEUED_PACKETS = 1500  # 30s burst budget

InboundResolverFn = Callable[[str, str, str], Awaitable[str]]


# ==================== 1. Pure-NumPy ITU-T G.711 PCMU / PCMA Codecs ====================

def _build_ulaw_tables() -> tuple[np.ndarray, np.ndarray]:
    # Decode LUT: 256 u-law bytes -> int16
    u = np.arange(256, dtype=np.int32)
    u_inv = (~u) & 0xFF
    sign = u_inv & 0x80
    exp = (u_inv >> 4) & 0x07
    mant = u_inv & 0x0F
    t = ((mant << 3) + 0x84) << exp
    t = t - 0x84
    dec = np.where(sign != 0, -t, t).astype("<i2")

    # Encode LUT: 65536 uint16 (signed int16 bit pattern) -> uint8 u-law
    s = np.arange(65536, dtype=np.uint16).view(np.int16).astype(np.int32)
    sgn = np.where(s < 0, 0x80, 0x00)
    mag = np.where(s < 0, -s, s)
    mag = np.minimum(mag, 32635) + 0x84
    exp_e = np.zeros(65536, dtype=np.int32)
    for bit_idx, thresh in ((7, 0x4000), (6, 0x2000), (5, 0x1000), (4, 0x0800), (3, 0x0400), (2, 0x0200), (1, 0x0100)):
        exp_e = np.where((exp_e == 0) & (mag >= thresh), bit_idx, exp_e)
    mant_e = (mag >> (exp_e + 3)) & 0x0F
    enc = ((~(sgn | (exp_e << 4) | mant_e)) & 0xFF).astype(np.uint8)
    return enc, dec


def _build_alaw_tables() -> tuple[np.ndarray, np.ndarray]:
    # Decode LUT: 256 A-law bytes -> int16
    a = np.arange(256, dtype=np.int32) ^ 0x55
    sign = a & 0x80
    seg = (a & 0x70) >> 4
    val = ((a & 0x0F) << 4) + 8
    val = np.where(seg > 0, (val + 0x100) << np.maximum(seg - 1, 0), val)
    dec = np.where(sign != 0, val, -val).astype("<i2")

    # Encode LUT: 65536 uint16 -> uint8 A-law
    s = np.arange(65536, dtype=np.uint16).view(np.int16).astype(np.int32)
    sgn = np.where(s >= 0, 0x80, 0x00)
    mag = np.where(s >= 0, s, -s - 1)
    mag = np.clip(mag, 0, 32767)
    seg_e = np.zeros(65536, dtype=np.int32)
    for idx, thresh in ((7, 0x4000), (6, 0x2000), (5, 0x1000), (4, 0x0800), (3, 0x0400), (2, 0x0200), (1, 0x0100)):
        seg_e = np.where((seg_e == 0) & (mag >= thresh), idx, seg_e)
    shift = np.where(seg_e == 0, 4, seg_e + 3)
    mant_e = (mag >> shift) & 0x0F
    enc = ((sgn | (seg_e << 4) | mant_e) ^ 0x55).astype(np.uint8)
    return enc, dec


_ULAW_ENC, _ULAW_DEC = _build_ulaw_tables()
_ALAW_ENC, _ALAW_DEC = _build_alaw_tables()


def pcmu_encode(pcm16_bytes: bytes) -> bytes:
    usable = len(pcm16_bytes) - (len(pcm16_bytes) % 2)
    if usable <= 0:
        return b""
    idx = np.frombuffer(pcm16_bytes[:usable], dtype="<u2")
    return _ULAW_ENC[idx].tobytes()


def pcmu_decode(g711_bytes: bytes) -> bytes:
    if not g711_bytes:
        return b""
    idx = np.frombuffer(g711_bytes, dtype=np.uint8)
    return _ULAW_DEC[idx].tobytes()


def pcma_encode(pcm16_bytes: bytes) -> bytes:
    usable = len(pcm16_bytes) - (len(pcm16_bytes) % 2)
    if usable <= 0:
        return b""
    idx = np.frombuffer(pcm16_bytes[:usable], dtype="<u2")
    return _ALAW_ENC[idx].tobytes()


def pcma_decode(g711_bytes: bytes) -> bytes:
    if not g711_bytes:
        return b""
    idx = np.frombuffer(g711_bytes, dtype=np.uint8)
    return _ALAW_DEC[idx].tobytes()


# ==================== 2. SIP Message & RTP Helpers ====================

def parse_sip_message(data: bytes) -> tuple[str, dict[str, str], str]:
    text = data.decode("utf-8", errors="replace")
    head, _, body = text.partition("\r\n\r\n")
    lines = head.split("\r\n")
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            key, value = line.split(":", 1)
            name, val = key.lower().strip(), value.strip()
            if name in headers:
                headers[name] += "\r\n" + key.strip() + ": " + val
            else:
                headers[name] = val
    return (lines[0] if lines else ""), headers, body


def digest_authorization(
    challenge: str,
    username: str,
    password: str,
    method: str,
    uri: str,
    *,
    nc: str = "00000001",
    cnonce: str | None = None,
) -> str:
    """Build RFC 2617 Digest MD5 Authorization header (supports both qop=auth and classic mode)."""
    values: dict[str, str] = {}
    for k, v_q, v_u in re.findall(r'(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))', challenge or ""):
        values[k.lower()] = v_q if v_q != "" else v_u
    realm = values.get("realm", "")
    nonce = values.get("nonce", "")
    opaque = values.get("opaque", "")
    qop_raw = values.get("qop", "")
    qop_opts = [p.strip().lower() for p in qop_raw.split(",") if p.strip()]

    def _md5(s: str) -> str:
        return hashlib.md5(s.encode("utf-8")).hexdigest()

    ha1 = _md5(f"{username}:{realm}:{password}")
    ha2 = _md5(f"{method}:{uri}")
    if "auth" in qop_opts:
        cn = cnonce or secrets.token_hex(8)
        resp = _md5(f"{ha1}:{nonce}:{nc}:{cn}:auth:{ha2}")
        parts = [
            f'Digest username="{username}"',
            f'realm="{realm}"',
            f'nonce="{nonce}"',
            f'uri="{uri}"',
            f'response="{resp}"',
            "algorithm=MD5",
            "qop=auth",
            f"nc={nc}",
            f'cnonce="{cn}"',
        ]
    else:
        resp = _md5(f"{ha1}:{nonce}:{ha2}")
        parts = [
            f'Digest username="{username}"',
            f'realm="{realm}"',
            f'nonce="{nonce}"',
            f'uri="{uri}"',
            f'response="{resp}"',
            "algorithm=MD5",
        ]
    if opaque:
        parts.append(f'opaque="{opaque}"')
    return ", ".join(parts)


def parse_rtp(data: bytes) -> tuple[int, int, bytes] | None:
    if len(data) < 12 or (data[0] >> 6) != 2:
        return None
    b0, b1 = data[0], data[1]
    pos = 12 + (b0 & 0x0F) * 4
    if b0 & 0x10:
        if len(data) < pos + 4:
            return None
        pos += 4 + int.from_bytes(data[pos + 2 : pos + 4], "big") * 4
    end = len(data)
    if b0 & 0x20:
        pad = data[-1]
        if 0 < pad <= end - pos:
            end -= pad
    if pos >= end:
        return None
    return b1 & 0x7F, int.from_bytes(data[2:4], "big"), data[pos:end]


def _detect_local_ip(target_host: str, target_port: int) -> str:
    """Detect the OS-selected outbound local IPv4 address toward the SIP server."""
    override = os.getenv("AICALL_SIP_ADVERTISE_HOST", "").strip()
    if override:
        return override
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect((target_host, target_port or 5060))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("0."):
                return ip
    except OSError:
        pass
    return "127.0.0.1"


def _is_addr_in_use(exc: OSError) -> bool:
    return getattr(exc, "winerror", None) == 10048 or exc.errno in (errno.EADDRINUSE, 10048)


@dataclass
class SipDialog:
    call_uuid: str
    sip_call_id: str
    direction: str  # outbound | inbound
    addr: tuple[str, int]
    from_header: str
    to_header: str
    cseq: int
    remote_rtp: tuple[str, int] | None = None
    early_remote_rtp: tuple[str, int] | None = None
    codec: str = "pcma"
    to_tag: str = ""
    invite_branch: str = ""
    remote_target: str = ""
    ack_request: bytes | None = None
    ack_addr: tuple[str, int] | None = None
    answered: bool = False
    ending: bool = False
    local_cseq: int = 1


# ==================== 3. 20ms-Paced RTP Protocol (G.711 <-> LiveCallExecutor) ====================

class SipRtpProtocol(asyncio.DatagramProtocol):
    def __init__(self, ua: "SipLineAgent") -> None:
        self.ua = ua
        self.transport: asyncio.DatagramTransport | None = None
        self.seq = random.randrange(65536)
        self.timestamp = random.randrange(2**32)
        self.ssrc = random.randrange(2**32)
        self._pending_frames: list[bytes] = []
        self._remainder = b""
        self._muted = False
        self._sender_task: asyncio.Task | None = None
        self._speaking_until = 0.0
        self._vad_buf = bytearray()
        self._vad_voiced_ms = 0
        self._vad_silence_ms = 0
        self._turn_task: asyncio.Task | None = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def reset_for_call(self) -> None:
        self._muted = False
        self._pending_frames.clear()
        self._remainder = b""
        self._speaking_until = 0.0
        self._vad_buf.clear()
        self._vad_voiced_ms = 0
        self._vad_silence_ms = 0

    def mute(self) -> None:
        self._muted = True
        self._pending_frames.clear()
        self._remainder = b""
        self._speaking_until = 0.0

    def flush(self) -> None:
        self._pending_frames.clear()
        self._remainder = b""
        self._speaking_until = 0.0

    def send_pcm(self, pcm8: bytes) -> None:
        if self._muted or not pcm8:
            return
        dlg = self.ua.dialog
        if not dlg or not self.transport:
            return
        codec = dlg.codec or "pcma"
        encoded = pcmu_encode(pcm8) if codec == "pcmu" else pcma_encode(pcm8)
        buf = self._remainder + encoded
        usable = len(buf) - (len(buf) % RTP_PACKET_SAMPLES)
        self._remainder = buf[usable:]
        for pos in range(0, usable, RTP_PACKET_SAMPLES):
            if len(self._pending_frames) >= MAX_RTP_QUEUED_PACKETS:
                self._pending_frames.pop(0)
            self._pending_frames.append(buf[pos : pos + RTP_PACKET_SAMPLES])
        if self._sender_task is None or self._sender_task.done():
            self._sender_task = asyncio.create_task(self._sender_loop())

    async def _sender_loop(self) -> None:
        loop = asyncio.get_running_loop()
        next_tick = loop.time()
        try:
            while self.transport and self.ua.dialog and not self.ua.dialog.ending:
                dlg = self.ua.dialog
                remote = dlg.remote_rtp or dlg.early_remote_rtp
                if self._pending_frames and remote and not self._muted:
                    frame = self._pending_frames.pop(0)
                    pt = 0 if (dlg.codec or "pcma") == "pcmu" else 8
                    hdr = struct.pack("!BBHII", 0x80, pt, self.seq, self.timestamp, self.ssrc)
                    with contextlib.suppress(OSError):
                        self.transport.sendto(hdr + frame, remote)
                    self.seq = (self.seq + 1) & 0xFFFF
                    self.timestamp = (self.timestamp + RTP_PACKET_SAMPLES) & 0xFFFFFFFF
                    self._speaking_until = time.monotonic() + 0.35
                elif not self._pending_frames:
                    # Exit loop cleanly when drained; restarts on next send_pcm
                    break
                next_tick += RTP_PACKET_INTERVAL
                sleep_s = next_tick - loop.time()
                if sleep_s > 0:
                    await asyncio.sleep(sleep_s)
                else:
                    next_tick = loop.time()
        except asyncio.CancelledError:
            pass

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        dlg = self.ua.dialog
        if not dlg or dlg.ending or not dlg.answered:
            return
        # Symmetric RTP learning: if remote RTP address was private/missing, adopt actual source
        if dlg.remote_rtp is None:
            dlg.remote_rtp = addr
        parsed = parse_rtp(data)
        if parsed is None:
            return
        pt, _, payload = parsed
        if pt not in (0, 8) or not payload:
            return
        # In hybrid mode, if a live WS stream is attached for this call, avoid duplicate ASR processing
        if self.ua.media_transport == "hybrid" and dlg.call_uuid in self.ua.state.active_media_streams:
            return
        pcm8 = pcmu_decode(payload) if pt == 0 else pcma_decode(payload)
        self.ua.call_executor.record_customer_audio(dlg.call_uuid, pcm8)
        self._ingest_vad(dlg.call_uuid, pcm8)

    def _ingest_vad(self, call_uuid: str, pcm8: bytes) -> None:
        asr_cfg = self.ua.state.configs.get("asr") or {}
        vad_thresh = max(120, int(asr_cfg.get("vadEnergyThreshold") or 420))
        silence_ms = max(350, int(asr_cfg.get("vadSilenceMs") or 650))
        rms = pcm16_rms(pcm8)
        now = time.monotonic()

        # Half-duplex echo suppression while AI is actively speaking over RTP
        if now < self._speaking_until:
            if rms >= vad_thresh * 2:
                self.flush()
            else:
                return

        if rms >= vad_thresh:
            self._vad_buf.extend(pcm8)
            self._vad_voiced_ms += 20
            self._vad_silence_ms = 0
        elif self._vad_voiced_ms > 0:
            self._vad_buf.extend(pcm8)
            self._vad_silence_ms += 20
            if self._vad_silence_ms >= silence_ms and self._vad_voiced_ms >= 180:
                utt = bytes(self._vad_buf)
                self._vad_buf.clear()
                self._vad_voiced_ms = 0
                self._vad_silence_ms = 0
                if self._turn_task is None or self._turn_task.done():
                    self._turn_task = asyncio.create_task(self._process_utterance(call_uuid, utt))

        if len(self._vad_buf) > PCM_RATE * 2 * 10:
            utt = bytes(self._vad_buf)
            self._vad_buf.clear()
            self._vad_voiced_ms = 0
            self._vad_silence_ms = 0
            if self._turn_task is None or self._turn_task.done():
                self._turn_task = asyncio.create_task(self._process_utterance(call_uuid, utt))

    async def _process_utterance(self, call_uuid: str, pcm8: bytes) -> None:
        try:
            asr_cfg = self.ua.state.configs.get("asr") or {}
            http_client = self.ua.http_client_getter() if self.ua.http_client_getter else None
            text = await transcribe_pcm16(pcm8, asr_cfg, http_client=http_client)
            if not text:
                return
            res = await self.ua.call_executor.handle_real_media_utterance(call_uuid, text)
            reply_pcm = res.get("replyPcm") or b""
            if reply_pcm:
                self.send_pcm(reply_pcm)
            if res.get("callEnded"):
                dur_s = min(6.0, len(reply_pcm) / float(PCM_RATE * 2) + 0.35) if reply_pcm else 0.1
                await asyncio.sleep(dur_s)
                await self.ua.hangup(call_uuid)
        except asyncio.CancelledError:
            pass
        except Exception as exc:  # noqa: BLE001
            log.warning("[%s] RTP utterance handling error: %s", self.ua.name, exc.__class__.__name__)

    async def stop(self) -> None:
        self.mute()
        for t in (self._sender_task, self._turn_task):
            if t and not t.done():
                t.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
        self._sender_task = None
        self._turn_task = None
        if self.transport:
            self.transport.abort()
            self.transport = None


# ==================== 4. Single SIP Line User Agent ====================

class SipLineAgent(asyncio.DatagramProtocol):
    def __init__(
        self,
        line_cfg: dict[str, Any],
        *,
        state: Any,
        call_executor: Any,
        inbound_resolver: InboundResolverFn | None = None,
        http_client_getter: Callable[[], Any] | None = None,
    ) -> None:
        self.line_id = int(line_cfg.get("id") or 0)
        self.name = str(line_cfg.get("name") or f"line-{self.line_id}")
        self.media_transport = str(line_cfg.get("mediaTransport") or "rtp").strip().lower()
        self.dial_mode = str(line_cfg.get("dialMode") or "sim").strip().lower()
        self.server_host = str(line_cfg.get("sipServer") or "").strip()
        self.server_port = int(line_cfg.get("sipPort") or 5060)
        self.username = str(line_cfg.get("username") or "").strip()
        self.password = str(line_cfg.get("password") or "")
        self.ws_ext = str(line_cfg.get("wsExt") or self.username).strip()
        self.codec = str(line_cfg.get("codec") or "pcma").strip().lower()
        if self.codec not in ("pcma", "pcmu"):
            self.codec = "pcma"

        self.state = state
        self.call_executor = call_executor
        self.inbound_resolver = inbound_resolver
        self.http_client_getter = http_client_getter

        self.server: tuple[str, int] = (self.server_host, self.server_port)
        self.advertise_host = "127.0.0.1"
        self.local_port = 0
        self.rtp_port = 0

        self.transport: asyncio.DatagramTransport | None = None
        self.rtp: SipRtpProtocol | None = None
        self.dialog: SipDialog | None = None

        self.registered = False
        self.sip_status = "registering"
        self.sip_error = ""
        self.registered_at = ""
        self.last_response_code = 0

        self.cseq = 1
        self.register_call_id = secrets.token_hex(12)
        self.register_tag = secrets.token_hex(6)
        self.register_challenge = ""
        self._register_auth_header_name = "Authorization"
        self._last_register_authorized = False
        self._register_auth_rejects = 0
        self._register_attempt = 0
        self._refresh_interval = 60.0
        self._invite_auth_attempts = 0
        self._sdp_session = random.randrange(2**30)
        self._sdp_version = 0

        self._refresh_task: asyncio.Task | None = None
        self._timeout_task: asyncio.Task | None = None
        self._bg_tasks: set[asyncio.Task] = set()
        self._stopped = False

    def config_signature(self) -> tuple[Any, ...]:
        return (
            self.server_host,
            self.server_port,
            self.username,
            self.password,
            self.media_transport,
            self.dial_mode,
        )

    @staticmethod
    def _user_agent() -> str:
        return os.getenv("SIP_USER_AGENT", "MicroSIP 4.2.3")

    def _branch(self) -> str:
        return "z9hG4bK" + secrets.token_hex(8)

    def _tag(self) -> str:
        return secrets.token_hex(6)

    def _contact(self) -> str:
        return f"<sip:{self.username}@{self.advertise_host}:{self.local_port}>"

    @staticmethod
    def _build_request(method: str, uri: str, headers: dict[str, str], body: str = "") -> bytes:
        body_bytes = body.encode("utf-8")
        lines = [
            f"{method} {uri} SIP/2.0",
            *[f"{k}: {v}" for k, v in headers.items()],
            f"Content-Length: {len(body_bytes)}",
            "",
            "",
        ]
        return "\r\n".join(lines).encode("utf-8") + body_bytes

    def _respond(
        self,
        code: int,
        reason: str,
        h: dict[str, str],
        addr: tuple[str, int],
        body: str = "",
        extra: dict[str, str] | None = None,
        to_tag: str | None = None,
    ) -> None:
        if not self.transport:
            return
        to_val = h.get("to", "")
        if "tag=" not in to_val:
            to_val = f"{to_val};tag={to_tag or self._tag()}"
        headers: dict[str, str] = {
            "Via": h.get("via", ""),
            "From": h.get("from", ""),
            "To": to_val,
            "Call-ID": h.get("call-id", ""),
            "CSeq": h.get("cseq", ""),
            "User-Agent": self._user_agent(),
        }
        if extra:
            headers.update(extra)
        body_bytes = body.encode("utf-8")
        head = "\r\n".join([
            f"SIP/2.0 {code} {reason}",
            *[f"{k}: {v}" for k, v in headers.items()],
            f"Content-Length: {len(body_bytes)}",
            "",
            "",
        ]).encode("utf-8")
        with contextlib.suppress(OSError):
            self.transport.sendto(head + body_bytes, addr)

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        # Async DNS resolve for SIP server (avoids blocking event loop!)
        try:
            infos = await loop.getaddrinfo(
                self.server_host,
                self.server_port,
                family=socket.AF_INET,
                type=socket.SOCK_DGRAM,
            )
            if infos:
                self.server = (str(infos[0][4][0]), int(infos[0][4][1]))
        except OSError as exc:
            self.sip_status = "error"
            self.sip_error = f"无法解析 SIP 服务器地址 {self.server_host}: {exc}"
            log.warning("[%s] %s", self.name, self.sip_error)
            return

        self.advertise_host = _detect_local_ip(self.server[0], self.server[1])

        # Bind SIP UDP socket (dynamic port in 5080..5200 with OS-assigned fallback)
        bound = False
        for port in list(range(5080 + (self.line_id % 40), 5200)) + [0]:
            try:
                transport, _ = await loop.create_datagram_endpoint(lambda: self, local_addr=("0.0.0.0", port))
                self.transport = transport  # type: ignore[assignment]
                sockname = transport.get_extra_info("sockname")
                self.local_port = int(sockname[1]) if sockname else port
                bound = True
                break
            except OSError as exc:
                if _is_addr_in_use(exc) and port != 0:
                    continue
                self.sip_status = "error"
                self.sip_error = f"SIP UDP 端口绑定失败: {exc}"
                log.warning("[%s] %s", self.name, self.sip_error)
                return
        if not bound:
            self.sip_status = "error"
            self.sip_error = "无可用 SIP UDP 端口"
            return

        # Bind even RTP UDP port
        for rport in list(range(20000 + (self.line_id % 100) * 2, 20998, 2)) + [0]:
            try:
                rtp_transport, rtp_proto = await loop.create_datagram_endpoint(
                    lambda: SipRtpProtocol(self), local_addr=("0.0.0.0", rport)
                )
                self.rtp = rtp_proto
                rsock = rtp_transport.get_extra_info("sockname")
                self.rtp_port = int(rsock[1]) if rsock else rport
                break
            except OSError:
                continue

        self.sip_status = "registering"
        self.sip_error = ""
        self._send_register()
        self._refresh_task = asyncio.create_task(self._refresh_loop())

    def _build_register_packet(self, authorization: str | None = None, expires: int = 300) -> bytes:
        uri = f"sip:{self.server_host}:{self.server_port}" if self.server_port != 5060 else f"sip:{self.server_host}"
        headers: dict[str, str] = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={self._branch()};rport",
            "Max-Forwards": "70",
            "From": f"<sip:{self.username}@{self.server_host}>;tag={self.register_tag}",
            "To": f"<sip:{self.username}@{self.server_host}>",
            "Call-ID": self.register_call_id,
            "CSeq": f"{self.cseq} REGISTER",
            "Contact": self._contact(),
            "Expires": str(expires),
            "Allow": SIP_ALLOW_METHODS,
            "User-Agent": self._user_agent(),
        }
        if authorization:
            headers[self._register_auth_header_name] = authorization
        self._last_register_authorized = bool(authorization)
        self.cseq += 1
        return self._build_request("REGISTER", uri, headers)

    def _send_register(self, authorization: str | None = None, expires: int = 300) -> None:
        if not self.transport or self._stopped:
            return
        pkt = self._build_register_packet(authorization=authorization, expires=expires)
        try:
            self.transport.sendto(pkt, self.server)
        except OSError as exc:
            self.sip_status = "error"
            self.sip_error = f"发送 SIP REGISTER 失败: {exc}"
            log.warning("[%s] %s", self.name, self.sip_error)
            return
        log.info("[%s] SIP REGISTER sent to %s:%s as %s (expires=%s)", self.name, self.server[0], self.server[1], self.username, expires)
        if expires > 0:
            self._register_attempt += 1
            if self._timeout_task and not self._timeout_task.done():
                self._timeout_task.cancel()
            self._timeout_task = asyncio.create_task(self._register_timeout(self._register_attempt))

    async def _register_timeout(self, attempt: int) -> None:
        try:
            await asyncio.sleep(5.0)
            if attempt == self._register_attempt and not self.registered and not self._stopped:
                self.sip_status = "timeout"
                self.sip_error = f"SIP 注册超时：5 秒内未收到 {self.server_host}:{self.server_port} 应答（请检查 SIP 地址、UDP 端口及防火墙）"
                log.warning("[%s] %s", self.name, self.sip_error)
        except asyncio.CancelledError:
            pass

    async def _refresh_loop(self) -> None:
        try:
            while not self._stopped:
                wait_s = self._refresh_interval if self.registered else 30.0
                await asyncio.sleep(wait_s)
                if self._stopped or not self.transport:
                    break
                auth: str | None = None
                if self.register_challenge:
                    uri = f"sip:{self.server_host}:{self.server_port}" if self.server_port != 5060 else f"sip:{self.server_host}"
                    auth = digest_authorization(self.register_challenge, self.username, self.password, "REGISTER", uri)
                self._register_auth_rejects = 0
                self._send_register(authorization=auth, expires=300)
        except asyncio.CancelledError:
            pass

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if self._stopped:
            return
        t = asyncio.create_task(self._handle_safely(data, addr))
        self._bg_tasks.add(t)
        t.add_done_callback(self._bg_tasks.discard)

    def error_received(self, exc: Exception) -> None:
        log.debug("[%s] SIP UDP error_received: %s", self.name, exc)

    def connection_lost(self, exc: Exception | None) -> None:
        self.transport = None
        self.registered = False
        if not self._stopped and exc:
            self.sip_status = "error"
            self.sip_error = f"SIP UDP 连接中断: {exc}"

    async def _handle_safely(self, data: bytes, addr: tuple[str, int]) -> None:
        try:
            await self._handle_message(data, addr)
        except asyncio.CancelledError:
            pass
        except Exception as exc:  # noqa: BLE001
            log.warning("[%s] SIP datagram handling failed: %s", self.name, exc.__class__.__name__)

    async def _handle_message(self, data: bytes, addr: tuple[str, int]) -> None:
        start, h, body = parse_sip_message(data)
        if not start:
            return
        cseq_hdr = h.get("cseq", "")

        # 1. REGISTER responses
        if start.startswith("SIP/2.0 ") and cseq_hdr.endswith("REGISTER"):
            parts = start.split(" ", 2)
            code = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
            reason = parts[2] if len(parts) > 2 else ""
            self.last_response_code = code

            if code in (401, 407):
                challenge = h.get("www-authenticate") if code == 401 else h.get("proxy-authenticate")
                if not challenge:
                    challenge = h.get("www-authenticate") or h.get("proxy-authenticate") or ""
                if self._last_register_authorized:
                    self._register_auth_rejects += 1
                    if self._register_auth_rejects >= 3:
                        self.registered = False
                        self.sip_status = "auth_failed"
                        self.sip_error = f"SIP 注册鉴权被拒 ({code})：请核对分机号「{self.username}」与 SIP 认证密码"
                        if self._timeout_task:
                            self._timeout_task.cancel()
                        log.warning("[%s] %s", self.name, self.sip_error)
                        return
                else:
                    self._register_auth_rejects = 0
                if challenge:
                    self.register_challenge = challenge
                    self._register_auth_header_name = "Proxy-Authorization" if code == 407 else "Authorization"
                    uri = f"sip:{self.server_host}:{self.server_port}" if self.server_port != 5060 else f"sip:{self.server_host}"
                    auth = digest_authorization(challenge, self.username, self.password, "REGISTER", uri)
                    self._send_register(authorization=auth, expires=300)
                return

            if 200 <= code < 300:
                self.registered = True
                self.sip_status = "registered"
                self.sip_error = ""
                self._register_auth_rejects = 0
                self.registered_at = datetime.now(timezone.utc).isoformat()
                if self._timeout_task:
                    self._timeout_task.cancel()
                # Track NAT received IP if server observed a different public/LAN IP
                via_top = h.get("via", "").split("\r\n")[0]
                m_rec = re.search(r"received=([0-9.]+)", via_top)
                if m_rec and m_rec.group(1) != self.advertise_host:
                    self.advertise_host = m_rec.group(1)
                # Respect server-granted Expires
                exp_match = re.search(r"expires=(\d+)", h.get("contact", ""), re.IGNORECASE)
                granted = int(exp_match.group(1)) if exp_match else int(h.get("expires") or 300)
                self._refresh_interval = float(min(60, max(20, granted // 2)))
                log.info("[%s] SIP REGISTER 200 OK — %s@%s:%s (refresh=%ss)", self.name, self.username, self.server_host, self.server_port, int(self._refresh_interval))
                return

            if code >= 400:
                self.registered = False
                self.sip_status = "auth_failed" if code in (403, 404) else "error"
                self.sip_error = f"SIP 服务器拒绝注册 ({code} {reason})：请核对分机号、密码与服务器白名单"
                if self._timeout_task:
                    self._timeout_task.cancel()
                log.warning("[%s] %s", self.name, self.sip_error)
                return

        # 2. OPTIONS keepalive
        if start.startswith("OPTIONS "):
            self._respond(200, "OK", h, addr, extra={"Contact": self._contact(), "Allow": SIP_ALLOW_METHODS})
            return

        # 3. Inbound INVITE / re-INVITE
        if start.startswith("INVITE "):
            await self._handle_inbound_invite(h, body, addr)
            return

        # 4. Outbound INVITE responses
        if start.startswith("SIP/2.0 ") and cseq_hdr.endswith("INVITE"):
            await self._handle_outbound_invite_response(start, h, body, addr)
            return

        # 5. BYE / CANCEL
        if start.startswith("BYE "):
            self._respond(200, "OK", h, addr)
            cid = h.get("call-id", "").strip()
            if self.dialog and self.dialog.sip_call_id == cid:
                call_uuid = self.dialog.call_uuid
                self.dialog.ending = True
                if self.rtp:
                    self.rtp.mute()
                self.dialog = None
                with contextlib.suppress(Exception):
                    await self.call_executor.control_call(call_uuid, "hangup", "对端 SIP 挂断")
            return

        if start.startswith("CANCEL "):
            self._respond(200, "OK", h, addr)
            cid = h.get("call-id", "").strip()
            if self.dialog and self.dialog.sip_call_id == cid and not self.dialog.answered:
                call_uuid = self.dialog.call_uuid
                self.dialog.ending = True
                if self.rtp:
                    self.rtp.mute()
                self.dialog = None
                with contextlib.suppress(Exception):
                    await self.call_executor.control_call(call_uuid, "hangup", "对端取消呼叫")
            return

        if start.startswith("ACK "):
            return

    # ==================== Inbound / Outbound INVITE & SDP ====================

    @staticmethod
    def _parse_remote_rtp(body: str) -> tuple[str, int] | None:
        m_host = re.search(r"c=IN IP4 ([^\s\r\n]+)", body or "")
        m_port = re.search(r"m=audio (\d+)", body or "")
        if m_host and m_port and int(m_port.group(1)) > 0:
            return m_host.group(1), int(m_port.group(1))
        return None

    def _negotiate_codec(self, body: str) -> str:
        offered: set[str] = set()
        m = re.search(r"m=audio\s+\d+\s+RTP/AVP((?:\s+\d+)+)", body or "")
        if m:
            pts = m.group(1).split()
            if "8" in pts:
                offered.add("pcma")
            if "0" in pts:
                offered.add("pcmu")
        if self.codec in offered or not offered:
            return self.codec
        return next(iter(offered))

    def _sdp_answer(self, codec: str) -> str:
        pt, name = (0, "PCMU") if codec == "pcmu" else (8, "PCMA")
        self._sdp_version += 1
        return (
            f"v=0\r\n"
            f"o=- {self._sdp_session} {self._sdp_version} IN IP4 {self.advertise_host}\r\n"
            f"s=AICall-SIP\r\n"
            f"c=IN IP4 {self.advertise_host}\r\n"
            f"t=0 0\r\n"
            f"m=audio {self.rtp_port} RTP/AVP {pt}\r\n"
            f"a=rtpmap:{pt} {name}/8000\r\n"
            f"a=sendrecv\r\n"
        )

    def _sdp_offer(self) -> str:
        pt, name = (0, "PCMU") if self.codec == "pcmu" else (8, "PCMA")
        other_pt, other_name = (8, "PCMA") if pt == 0 else (0, "PCMU")
        self._sdp_version += 1
        return (
            f"v=0\r\n"
            f"o=- {self._sdp_session} {self._sdp_version} IN IP4 {self.advertise_host}\r\n"
            f"s=pjmedia\r\n"
            f"b=AS:84\r\n"
            f"t=0 0\r\n"
            f"m=audio {self.rtp_port} RTP/AVP {pt} {other_pt} 101\r\n"
            f"c=IN IP4 {self.advertise_host}\r\n"
            f"a=sendrecv\r\n"
            f"a=rtpmap:{pt} {name}/8000\r\n"
            f"a=rtpmap:{other_pt} {other_name}/8000\r\n"
            f"a=rtpmap:101 telephone-event/8000\r\n"
            f"a=fmtp:101 0-16\r\n"
        )

    @staticmethod
    def _uri_user(header: str) -> str:
        m = re.search(r"sip:([^@>;:]+)", header or "")
        return m.group(1) if m else "unknown"

    async def _handle_inbound_invite(self, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        sip_cid = h.get("call-id", "").strip() or secrets.token_hex(8)
        # Re-INVITE refresh for active dialog
        if self.dialog and self.dialog.sip_call_id == sip_cid:
            new_rtp = self._parse_remote_rtp(body)
            if new_rtp:
                self.dialog.remote_rtp = new_rtp
            self.dialog.codec = self._negotiate_codec(body)
            self._respond(
                200,
                "OK",
                h,
                addr,
                body=self._sdp_answer(self.dialog.codec),
                extra={"Contact": self._contact(), "Content-Type": "application/sdp"},
                to_tag=self.dialog.to_tag or None,
            )
            return

        if self.dialog and not self.dialog.ending:
            self._respond(486, "Busy Here", h, addr)
            return

        caller = self._uri_user(h.get("from", ""))
        remote_rtp = self._parse_remote_rtp(body)
        codec = self._negotiate_codec(body)
        to_tag = self._tag()

        call_uuid = ""
        if self.inbound_resolver is not None:
            call_uuid = await self.inbound_resolver(sip_cid, self.ws_ext or self.username, caller)
        if not call_uuid:
            self._respond(480, "Temporarily Unavailable", h, addr)
            return

        contact_m = re.search(r"<([^>]+)>", h.get("contact", ""))
        cseq_num = int((h.get("cseq", "1").split()[0]) or "1")
        self.dialog = SipDialog(
            call_uuid=call_uuid,
            sip_call_id=sip_cid,
            direction="inbound",
            addr=addr,
            from_header=h.get("from", ""),
            to_header=h.get("to", "") if "tag=" in h.get("to", "") else f"{h.get('to', '')};tag={to_tag}",
            cseq=cseq_num,
            remote_rtp=remote_rtp,
            codec=codec,
            to_tag=to_tag,
            remote_target=contact_m.group(1) if contact_m else "",
            answered=True,
        )
        if self.rtp:
            self.rtp.reset_for_call()

        self._respond(180, "Ringing", h, addr, to_tag=to_tag)
        self._respond(
            200,
            "OK",
            h,
            addr,
            body=self._sdp_answer(codec),
            extra={"Contact": self._contact(), "Content-Type": "application/sdp"},
            to_tag=to_tag,
        )
        await self.call_executor.mark_media_connected(call_uuid)
        opening = await self.call_executor.wait_opening_pcm(call_uuid, timeout=2.5)
        if opening and self.rtp and (self.media_transport != "hybrid" or call_uuid not in self.state.active_media_streams):
            self.rtp.send_pcm(opening)

    async def dial_outbound(self, phone: str, call_uuid: str) -> str:
        """Initiate an outbound SIP INVITE over UDP for real RTP/hybrid calls."""
        if not self.transport or not self.registered:
            raise RuntimeError(f"SIP 线路「{self.name}」尚未注册成功（当前状态：{self.sip_status}），请先检查注册状态")
        if self.dialog and not self.dialog.ending:
            raise RuntimeError(f"SIP 线路「{self.name}」当前已有正在进行的通话")

        clean_phone = (phone or "").strip()
        sip_cid = str(uuid.uuid4())
        uri = f"sip:{clean_phone}@{self.server_host}:{self.server_port}"
        tag, branch = self._tag(), self._branch()
        cseq_num = self.cseq
        self.cseq += 1
        self._invite_auth_attempts = 0
        headers: dict[str, str] = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={branch};rport",
            "Max-Forwards": "70",
            "From": f"<sip:{self.username}@{self.server_host}>;tag={tag}",
            "To": f"<sip:{clean_phone}@{self.server_host}>",
            "Contact": self._contact(),
            "Call-ID": sip_cid,
            "CSeq": f"{cseq_num} INVITE",
            **PJSIP_COMPAT_HEADERS,
            "User-Agent": self._user_agent(),
            "Content-Type": "application/sdp",
        }
        self.dialog = SipDialog(
            call_uuid=call_uuid,
            sip_call_id=sip_cid,
            direction="outbound",
            addr=self.server,
            from_header=headers["From"],
            to_header=headers["To"],
            cseq=cseq_num,
            codec=self.codec,
            invite_branch=branch,
            remote_target=uri,
        )
        if self.rtp:
            self.rtp.reset_for_call()
        self.call_executor.bind_external_alias(call_uuid, sip_cid)
        self.transport.sendto(self._build_request("INVITE", uri, headers, self._sdp_offer()), self.server)
        log.info("[%s] SIP INVITE sent to %s (callUuid=%s, sipCallId=%s)", self.name, clean_phone, call_uuid, sip_cid)
        return sip_cid

    async def _handle_outbound_invite_response(self, start: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        dlg = self.dialog
        if not dlg or dlg.sip_call_id != h.get("call-id", "").strip():
            return
        parts = start.split(" ", 2)
        code = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
        reason = parts[2] if len(parts) > 2 else ""

        if code in (180, 183):
            early = self._parse_remote_rtp(body)
            if early:
                dlg.early_remote_rtp = early
            return

        if code in (401, 407):
            self._send_ack(h, addr, dlg.remote_target)
            if self._invite_auth_attempts >= 2:
                await self._fail_outbound(dlg, f"外呼 SIP 鉴权失败 ({code})")
                return
            self._invite_auth_attempts += 1
            challenge = h.get("proxy-authenticate") if code == 407 else h.get("www-authenticate")
            if not challenge:
                await self._fail_outbound(dlg, f"外呼 SIP 鉴权缺少挑战头 ({code})")
                return
            auth_hdr_name = "Proxy-Authorization" if code == 407 else "Authorization"
            auth = digest_authorization(challenge, self.username, self.password, "INVITE", dlg.remote_target)
            branch = self._branch()
            cseq_num = self.cseq
            self.cseq += 1
            dlg.cseq = cseq_num
            dlg.invite_branch = branch
            headers: dict[str, str] = {
                "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={branch};rport",
                "Max-Forwards": "70",
                "From": dlg.from_header,
                "To": dlg.to_header,
                "Contact": self._contact(),
                "Call-ID": dlg.sip_call_id,
                "CSeq": f"{cseq_num} INVITE",
                auth_hdr_name: auth,
                **PJSIP_COMPAT_HEADERS,
                "User-Agent": self._user_agent(),
                "Content-Type": "application/sdp",
            }
            if self.transport:
                self.transport.sendto(self._build_request("INVITE", dlg.remote_target, headers, self._sdp_offer()), self.server)
            return

        if 200 <= code < 300:
            contact_m = re.search(r"<([^>]+)>", h.get("contact", ""))
            target_uri = contact_m.group(1) if contact_m else dlg.remote_target
            dlg.remote_target = target_uri
            dlg.to_header = h.get("to", dlg.to_header)
            ack_pkt = self._send_ack(h, addr, target_uri)
            dlg.ack_request = ack_pkt
            dlg.ack_addr = addr
            if dlg.answered:
                return
            dlg.answered = True
            dlg.remote_rtp = self._parse_remote_rtp(body) or dlg.early_remote_rtp
            dlg.codec = self._negotiate_codec(body)
            await self.call_executor.mark_media_connected(dlg.call_uuid)
            opening = await self.call_executor.wait_opening_pcm(dlg.call_uuid, timeout=2.5)
            if opening and self.rtp and (self.media_transport != "hybrid" or dlg.call_uuid not in self.state.active_media_streams):
                self.rtp.send_pcm(opening)
            return

        if code >= 400:
            self._send_ack(h, addr, dlg.remote_target)
            await self._fail_outbound(dlg, f"SIP 外呼失败 ({code} {reason})")

    def _send_ack(self, h: dict[str, str], addr: tuple[str, int], target_uri: str) -> bytes:
        cseq_num = (h.get("cseq", "1").split()[0]) or "1"
        headers = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={self._branch()};rport",
            "Max-Forwards": "70",
            "From": h.get("from", ""),
            "To": h.get("to", ""),
            "Call-ID": h.get("call-id", ""),
            "CSeq": f"{cseq_num} ACK",
            "User-Agent": self._user_agent(),
        }
        pkt = self._build_request("ACK", target_uri or f"sip:{self.server_host}", headers)
        if self.transport:
            with contextlib.suppress(OSError):
                self.transport.sendto(pkt, addr)
        return pkt

    async def _fail_outbound(self, dlg: SipDialog, reason: str) -> None:
        dlg.ending = True
        if self.rtp:
            self.rtp.mute()
        self.dialog = None
        with contextlib.suppress(Exception):
            await self.call_executor.control_call(dlg.call_uuid, "hangup", reason)

    async def hangup(self, call_uuid: str) -> bool:
        dlg = self.dialog
        if not dlg or dlg.call_uuid != call_uuid:
            return False
        dlg.ending = True
        if self.rtp:
            self.rtp.mute()
        if self.transport:
            if not dlg.answered and dlg.direction == "outbound":
                headers = {
                    "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={dlg.invite_branch};rport",
                    "Max-Forwards": "70",
                    "From": dlg.from_header,
                    "To": dlg.to_header,
                    "Call-ID": dlg.sip_call_id,
                    "CSeq": f"{dlg.cseq} CANCEL",
                    "User-Agent": self._user_agent(),
                }
                with contextlib.suppress(OSError):
                    self.transport.sendto(self._build_request("CANCEL", dlg.remote_target, headers), dlg.addr)
            else:
                from_hdr = dlg.to_header if dlg.direction == "inbound" else dlg.from_header
                to_hdr = dlg.from_header if dlg.direction == "inbound" else dlg.to_header
                cseq_num = self.cseq
                self.cseq += 1
                headers = {
                    "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={self._branch()};rport",
                    "Max-Forwards": "70",
                    "From": from_hdr,
                    "To": to_hdr,
                    "Call-ID": dlg.sip_call_id,
                    "CSeq": f"{cseq_num} BYE",
                    "User-Agent": self._user_agent(),
                }
                target = dlg.remote_target or f"sip:{self.server_host}"
                with contextlib.suppress(OSError):
                    self.transport.sendto(self._build_request("BYE", target, headers), dlg.addr)
        self.dialog = None
        return True

    async def stop(self) -> None:
        self._stopped = True
        for t in (self._refresh_task, self._timeout_task):
            if t and not t.done():
                t.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
        if self.dialog:
            with contextlib.suppress(Exception):
                await self.hangup(self.dialog.call_uuid)
        if self.transport:
            if self.registered:
                auth: str | None = None
                if self.register_challenge:
                    uri = f"sip:{self.server_host}:{self.server_port}" if self.server_port != 5060 else f"sip:{self.server_host}"
                    auth = digest_authorization(self.register_challenge, self.username, self.password, "REGISTER", uri)
                with contextlib.suppress(OSError):
                    self.transport.sendto(self._build_register_packet(authorization=auth, expires=0), self.server)
            self.transport.abort()
            self.transport = None
        if self.rtp:
            await self.rtp.stop()
            self.rtp = None
        for t in list(self._bg_tasks):
            t.cancel()
        self._bg_tasks.clear()
        self.registered = False
        self.sip_status = "disabled"

    def status_dict(self) -> dict[str, Any]:
        return {
            "lineId": self.line_id,
            "name": self.name,
            "sipStatus": self.sip_status,
            "registered": self.registered,
            "sipError": self.sip_error,
            "localAddr": f"{self.advertise_host}:{self.local_port}" if self.local_port else "",
            "rtpPort": self.rtp_port,
            "registeredAt": self.registered_at,
            "lastResponseCode": self.last_response_code,
            "activeCallUuid": self.dialog.call_uuid if self.dialog else "",
        }


# ==================== 5. Multi-Line SIP Manager ====================

class SipLineManager:
    """Manages SIP/UDP User Agents across all configured lines with diff-based hot reload."""

    def __init__(
        self,
        *,
        state: Any,
        call_executor: Any,
        inbound_resolver: InboundResolverFn | None = None,
        http_client_getter: Callable[[], Any] | None = None,
    ) -> None:
        self._state = state
        self._call_executor = call_executor
        self._inbound_resolver = inbound_resolver
        self._http_client_getter = http_client_getter
        self._agents: dict[int, SipLineAgent] = {}
        self._lock = asyncio.Lock()

    @staticmethod
    def _needs_sip_ua(line: dict[str, Any]) -> bool:
        if not line.get("enabled"):
            return False
        server = str(line.get("sipServer") or "").strip()
        user = str(line.get("username") or "").strip()
        transport = str(line.get("mediaTransport") or "rtp").strip().lower()
        return bool(server and user and transport in ("rtp", "hybrid"))

    async def reconcile(self, lines: list[dict[str, Any]]) -> None:
        """Start/stop/rebuild SipLineAgents cleanly based on latest line snapshot (preserves unchanged registered UAs)."""
        async with self._lock:
            desired_by_id: dict[int, dict[str, Any]] = {}
            for line in lines or []:
                lid = int(line.get("id") or 0)
                if lid > 0 and self._needs_sip_ua(line):
                    desired_by_id[lid] = line

            # Stop removed or disabled agents
            for lid in list(self._agents.keys()):
                if lid not in desired_by_id:
                    agent = self._agents.pop(lid)
                    with contextlib.suppress(Exception):
                        await agent.stop()

            # Start new or changed agents
            for lid, cfg in desired_by_id.items():
                existing = self._agents.get(lid)
                probe_sig = (
                    str(cfg.get("sipServer") or "").strip(),
                    int(cfg.get("sipPort") or 5060),
                    str(cfg.get("username") or "").strip(),
                    str(cfg.get("password") or ""),
                    str(cfg.get("mediaTransport") or "rtp").strip().lower(),
                    str(cfg.get("dialMode") or "sim").strip().lower(),
                )
                if existing is not None and existing.config_signature() == probe_sig and not existing._stopped:
                    existing.name = str(cfg.get("name") or existing.name)
                    continue
                if existing is not None:
                    with contextlib.suppress(Exception):
                        await existing.stop()
                agent = SipLineAgent(
                    cfg,
                    state=self._state,
                    call_executor=self._call_executor,
                    inbound_resolver=self._inbound_resolver,
                    http_client_getter=self._http_client_getter,
                )
                self._agents[lid] = agent
                await agent.start()

    async def restart_line(self, line_id: int) -> dict[str, Any]:
        """Force unregister + fresh REGISTER for a specific line."""
        async with self._lock:
            target_cfg = next((l for l in (self._state.lines or []) if int(l.get("id") or 0) == int(line_id)), None)
            existing = self._agents.pop(int(line_id), None)
            if existing is not None:
                with contextlib.suppress(Exception):
                    await existing.stop()
            if not target_cfg:
                return {"lineId": line_id, "sipStatus": "not_found", "registered": False, "sipError": "线路未加载"}
            if not self._needs_sip_ua(target_cfg):
                return self._non_sip_status(target_cfg)
            agent = SipLineAgent(
                target_cfg,
                state=self._state,
                call_executor=self._call_executor,
                inbound_resolver=self._inbound_resolver,
                http_client_getter=self._http_client_getter,
            )
            self._agents[int(line_id)] = agent
            await agent.start()
            return agent.status_dict()

    async def dial_outbound(self, line_id: int, phone: str, call_uuid: str) -> str:
        agent = self._agents.get(int(line_id))
        if agent is None:
            raise RuntimeError(f"SIP 线路 #{line_id} 未启动（请确认线路已启用且已配置 SIP 服务器与分机）")
        return await agent.dial_outbound(phone, call_uuid)

    async def hangup_call(self, call_uuid: str) -> bool:
        for agent in list(self._agents.values()):
            if agent.dialog and agent.dialog.call_uuid == call_uuid:
                return await agent.hangup(call_uuid)
        return False

    def send_agent_audio(self, call_uuid: str, pcm8: bytes) -> bool:
        for agent in list(self._agents.values()):
            if agent.dialog and agent.dialog.call_uuid == call_uuid and agent.rtp:
                agent.rtp.send_pcm(pcm8)
                return True
        return False

    def mute_call(self, call_uuid: str) -> None:
        for agent in list(self._agents.values()):
            if agent.dialog and agent.dialog.call_uuid == call_uuid and agent.rtp:
                agent.rtp.mute()

    @staticmethod
    def _non_sip_status(line: dict[str, Any]) -> dict[str, Any]:
        lid = int(line.get("id") or 0)
        enabled = bool(line.get("enabled"))
        transport = str(line.get("mediaTransport") or "rtp").strip().lower()
        if not enabled:
            status, err = "disabled", ""
        elif transport == "ws":
            status, err = "ws_only", ""
        else:
            status, err = "not_configured", "未配置 SIP 服务器或分机账号"
        return {
            "lineId": lid,
            "name": str(line.get("name") or ""),
            "sipStatus": status,
            "registered": False,
            "sipError": err,
            "localAddr": "",
            "rtpPort": 0,
            "registeredAt": "",
            "lastResponseCode": 0,
            "activeCallUuid": "",
        }

    def status_snapshot(self) -> dict[str, dict[str, Any]]:
        out: dict[str, dict[str, Any]] = {}
        for line in self._state.lines or []:
            lid = int(line.get("id") or 0)
            if lid <= 0:
                continue
            agent = self._agents.get(lid)
            out[str(lid)] = agent.status_dict() if agent is not None else self._non_sip_status(line)
        return out

    async def stop_all(self) -> None:
        async with self._lock:
            agents = list(self._agents.values())
            self._agents.clear()
        for agent in agents:
            with contextlib.suppress(Exception):
                await agent.stop()
