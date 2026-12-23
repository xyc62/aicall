"""Python 3.13-native SIP/UDP User Agent + pure-NumPy G.711 (PCMU/PCMA) 20ms RTP engine for AICall voice-runtime.

  - Pure-NumPy ITU-T G.711 u-law / A-law LUT codecs (zero `audioop` dependency on Python 3.13)
  - RFC 3261 SIP/UDP REGISTER with 401/407 Digest auth (MD5 / SHA-256, qop="auth" & classic RFC 2617),
    3-strike auth circuit-breaker, Via received/rport NAT tracking, 60s NAT keepalive refresh & graceful Expires:0 unregister
  - UDP retransmission (timer T1/T2, B/F) for every request, INVITE ring timeout with CANCEL, OPTIONS keepalive 200 OK,
    inbound INVITE + re-INVITE + 486 busy, outbound INVITE + 401/407 auth + 180/183 + 200/ACK, Record-Route aware BYE,
    CANCEL teardown, late-200 ACK+BYE guard, and Windows Proactor-safe UDP abort() + bind retry
  - 20ms-paced G.711 RTP sender (wall-clock timestamps, talkspurt marker, symmetric RTP learning, silence keepalive)
    with barge-in flush & mute, plus uplink RMS VAD + ASR bridge into LiveCallExecutor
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
from collections import OrderedDict, deque
from dataclasses import dataclass, field
from datetime import datetime, timezone
from typing import Any, Awaitable, Callable

import numpy as np

from .media_engines import PCM_RATE, pcm16_rms, transcribe_pcm16

log = logging.getLogger("aicall.sip_ua")

SIP_ALLOW_METHODS = "INVITE, ACK, BYE, CANCEL, UPDATE, OPTIONS, REGISTER"
PJSIP_COMPAT_HEADERS = {
    "Allow": "PRACK, INVITE, ACK, BYE, CANCEL, UPDATE, INFO, SUBSCRIBE, NOTIFY, REFER, MESSAGE, OPTIONS",
    "Supported": "replaces, 100rel, timer, norefersub",
    "Session-Expires": "1800",
    "Min-SE": "90",
}
RTP_PACKET_SAMPLES = 160       # 20ms @ 8kHz
RTP_FRAME_BYTES = 320          # one 20 ms frame as 16-bit PCM, the unit the VAD counts in
RTP_PACKET_INTERVAL = 0.020    # 20ms
MAX_RTP_QUEUED_PACKETS = 2850  # 57s burst budget (aisip: 3s send queue + 57s pending)
SIP_CODEC_PT = {"pcmu": 0, "pcma": 8}       # static RTP payload types for G.711
SIP_CODEC_NAME = {"pcmu": "PCMU", "pcma": "PCMA"}
SIP_T1 = 0.5                   # RFC 3261 initial RTT estimate
SIP_T2 = 4.0                   # RFC 3261 retransmission interval cap
SIP_TX_TIMEOUT = 32.0          # timer B / timer F (64*T1)
DEFAULT_INVITE_TIMEOUT = 30.0  # ring timeout (aisip max_ring_seconds); the control plane reaps unanswered calls at 60s
DEFAULT_REGISTER_TIMEOUT = 5.0 # how long a REGISTER may go unanswered before the line shows "timeout"
DEFAULT_RTP_KEEPALIVE = 5.0    # seconds between silent RTP frames before the call is answered (keeps NAT pinholes open)
MAX_NONCE_TRACKED = 256
LATE_DIALOG_TTL = 32.0         # how long to keep a torn-down outbound dialog for a possible late 200 OK
STOP_FLUSH_DELAY = 0.3         # let final BYE / unregister datagrams leave the socket before it is aborted
RTP_INACTIVITY_TIMEOUT = 6.0   # seconds without any RTP from the peer before an answered call is considered dead (aisip media_quiet_seconds)
OPENING_WAIT_SEC = 15.0        # how long the greeting may still be synthesising after the callee answered
MAX_RX_QUEUE = 256             # SIP datagrams allowed to wait; beyond that new ones are dropped and counted
# Call behaviour, same values as aisip engine.py
BARGE_IN_GRACE_MS = 650.0      # the first part of a line is never cut: telephone echo returns fragments of it
BARGE_IN_SPEECH_MS = 160.0     # a loud voice (>= 2x threshold) interrupts after this long
BARGE_IN_LOUD_FACTOR = 2.0
BARGE_IN_WEAK_SPEECH_MS = 420.0  # a voice barely over the threshold must last this long (coughs and echoes do not)
BARGE_PREROLL_SEC = 0.6        # speech kept while the barge-in decision is pending, so the first syllable is not lost
ECHO_TAIL_SEC = 0.5            # after our last packet the peer's speaker still returns our echo for this long
VAD_SILENCE_MS = 800           # trailing silence that ends a customer turn
VAD_ONSET_MS = 120             # a turn opens once the window holds this much voice
VAD_ONSET_WINDOW_MS = 300
VAD_ONSET_HOLD_MS = 300        # voice that never reaches the onset threshold is dropped after this much silence
VAD_WARMUP_FRAMES = 60         # frames collected before the noise floor is seeded
VAD_MAX_TURN_SEC = 20.0
OPENING_GATE_MAX_SEC = 5.0     # the opening gate opens by itself if the greeting never goes out
END_GRACE_PLAYBACK_CAP = 60.0  # the farewell always plays out, up to this long
END_GRACE_SECONDS = 1.5        # pause after the farewell before the BYE (window for a last word)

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


def _split_headers(joined: str) -> list[str]:
    """Values of a header that may repeat.

    parse_sip_message keeps the first occurrence bare and appends later ones as "\\r\\nName: value",
    so only the lines after the first carry a name prefix (the bare value itself contains "sip:").
    """
    lines = (joined or "").split("\r\n")
    values = [lines[0].strip()] if lines and lines[0].strip() else []
    values += [line.split(":", 1)[1].strip() for line in lines[1:] if ":" in line]
    return values


def _via_branch(via_header: str) -> str:
    """Branch of the top Via header (identifies the client transaction a response belongs to)."""
    top = (via_header or "").split("\r\n")[0]
    m = re.search(r"branch=([^;>\s]+)", top)
    return m.group(1) if m else ""


def _tx_key(branch: str, method: str) -> str:
    """CANCEL shares the branch of the INVITE it belongs to, so it needs a transaction slot of its own."""
    return f"{branch}#CANCEL" if (method or "").upper() == "CANCEL" else branch


def _is_loose_route(uri: str) -> bool:
    return re.search(r";\s*lr\s*(?:;|$)", _bare_uri(uri), re.IGNORECASE) is not None


def _parse_status(start_line: str) -> tuple[int, str]:
    parts = start_line.split(" ", 2)
    code = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
    return code, (parts[2] if len(parts) > 2 else "")


def _uri_target(uri: str) -> tuple[str, int]:
    """(host, port) a SIP URI points at; port defaults to 5060."""
    u = (uri or "").strip().strip("<>").strip()
    m = re.match(r"(?:sip|sips):(?:[^@]*@)?([^;:\s>]+)(?::(\d+))?", u)
    if not m:
        return "", 0
    return m.group(1), int(m.group(2) or 5060)


def _bare_uri(uri: str) -> str:
    """URI as it must appear on a request line (Contact / Record-Route values carry angle brackets)."""
    return (uri or "").strip().strip("<>").strip()


def _parse_session_expires(value: str) -> tuple[int, str]:
    """(seconds, refresher) of a Session-Expires header; (0, "") when absent."""
    m = re.match(r"\s*(\d+)\s*(?:;\s*refresher\s*=\s*(\w+))?", value or "", re.IGNORECASE)
    if not m:
        return 0, ""
    return int(m.group(1)), (m.group(2) or "").lower()


def _auth_hasher(algorithm: str | None) -> tuple[Callable[[str], str], str]:
    name = (algorithm or "md5").strip().lower().replace("_", "-")
    if name in ("sha-512-256", "sha512-256"):
        return lambda s: hashlib.sha512(s.encode("utf-8")).hexdigest()[:64], "SHA-512-256"
    if name in ("sha-256", "sha256"):
        return lambda s: hashlib.sha256(s.encode("utf-8")).hexdigest(), "SHA-256"
    return lambda s: hashlib.md5(s.encode("utf-8")).hexdigest(), "MD5"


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
    """Build RFC 2617 Digest Authorization header (qop=auth and classic mode; MD5, SHA-256 or SHA-512-256)."""
    values: dict[str, str] = {}
    for k, v_q, v_u in re.findall(r'(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))', challenge or ""):
        values[k.lower()] = v_q if v_q != "" else v_u
    realm = values.get("realm", "")
    nonce = values.get("nonce", "")
    opaque = values.get("opaque", "")
    qop_raw = values.get("qop", "")
    qop_opts = [p.strip().lower() for p in qop_raw.split(",") if p.strip()]
    _md5, algorithm = _auth_hasher(values.get("algorithm"))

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
            f"algorithm={algorithm}",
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
            f"algorithm={algorithm}",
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


def _env_float(name: str, default: float) -> float:
    try:
        return float(os.getenv(name, str(default)))
    except ValueError:
        return default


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
    rtp_peer_learned: bool = False
    codec: str = "pcma"
    to_tag: str = ""
    invite_branch: str = ""
    remote_target: str = ""
    route_set: list[str] = field(default_factory=list)
    auth_attempts: int = 0
    answered: bool = False
    ending: bool = False
    provisional_seen: bool = False
    invite_cseq: int = 0
    bye_auth_attempts: int = 0
    session_expires: int = 0
    session_refresher: str = ""
    last_request_uri: str = ""  # Request-URI of the last in-dialog request: a challenged retry must sign the same URI
    invite_headers: dict[str, str] | None = None  # inbound only: the INVITE we answered, for a late CANCEL / 487
    invite_addr: tuple[str, int] | None = None


@dataclass
class _PendingTx:
    """A request sent over UDP that must be retransmitted until a response arrives."""

    packet: bytes
    addr: tuple[str, int]
    method: str
    branch: str
    call_id: str
    next_at: float
    interval: float
    deadline: float
    created_at: float
    provisional_seen: bool = False
    on_timeout: Callable[[SipDialog | None], Awaitable[None]] | None = None
    dialog: SipDialog | None = None


# ==================== 3. 20ms-Paced RTP Protocol (G.711 <-> LiveCallExecutor) ====================

class SipRtpProtocol(asyncio.DatagramProtocol):
    def __init__(self, ua: "SipLineAgent") -> None:
        self.ua = ua
        self.transport: asyncio.DatagramTransport | None = None
        self.seq = random.randrange(65536)
        self._ts_base = random.randrange(2**32)
        self._rtp_clock = 0  # samples handed to the wire for this call: the RTP clock counts what we actually send
        self.ssrc = random.randrange(2**32)
        self._pending_frames: list[bytes] = []
        self._remainder = b""
        self._muted = False
        self._force_burst = False  # a human-agent utterance plays even while the AI is muted
        self._sender_task: asyncio.Task | None = None
        self._keepalive_task: asyncio.Task | None = None
        self._speech_sent_at = 0.0       # when the last speech frame left (silence and keepalive frames do not count)
        self._speech_started_at = 0.0    # when the current line started (barge-in grace)
        self._last_sent_at = 0.0
        self._playback = {"start": 0.0, "dur": 0.0}
        self._vad_buf = bytearray()
        self._vad_preroll: deque[bytes] = deque(maxlen=12)  # 240ms ring pre-roll so quiet initial syllables are preserved
        self._rx_carry = bytearray()    # inbound PCM left over below one 20 ms frame, until it makes a whole one
        self._vad_silence_ms = 0
        self._turn_open = False          # a customer turn is being collected
        self._onset_buf = bytearray()    # voice heard before the onset threshold is reached
        self._onset_window: deque[int] = deque(maxlen=VAD_ONSET_WINDOW_MS // 20)   # voiced ms per 20ms frame
        self._vad_noise_floor: float | None = None
        self._vad_warmup: list[int] = []
        self._vad_threshold = 0.0
        self._barge_speech_ms = 0
        self._barge_loud_ms = 0
        self._barge_preroll = bytearray()
        self._answered_at = 0.0
        self._opening_pending = False    # opening gate: nothing becomes a turn before the greeting is on the line
        self._farewell = False           # the last line of the call plays to the end
        self._turn_started_at = 0.0      # when the customer's open turn began (earlier than the line on the air?)
        self._turn_task: asyncio.Task | None = None
        self._queued_utterance = bytearray()  # speech that arrived while a turn was still being processed
        self._queued_started_at = 0.0    # when that speech began (the earliest of its parts)
        self._last_recv_at = 0.0              # monotonic time of the last RTP packet from the peer
        self._watchdog_task: asyncio.Task | None = None
        self._reset_stats()  # keepalive frames may go out before a call resets the per-call counters

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def _reset_stats(self) -> None:
        self.stats = {"inPackets": 0, "inBytes": 0, "outPackets": 0, "outBytes": 0, "droppedOtherSource": 0}

    def reset_for_call(self) -> None:
        self._muted = False
        self._clear_queue()
        self._rtp_clock = 0
        # A new SSRC goes with the reset clock: under the old one the timestamps would jump backwards, which some
        # receivers treat as a stale stream
        self.ssrc = random.randrange(2**32)
        self._last_sent_at = 0.0
        self._speech_sent_at = 0.0
        self._speech_started_at = 0.0
        self._vad_buf.clear()
        self._vad_preroll.clear()
        self._rx_carry.clear()
        self._queued_utterance.clear()
        self._queued_started_at = 0.0
        self._vad_silence_ms = 0
        self._turn_open = False
        self._turn_started_at = 0.0
        self._onset_buf.clear()
        self._onset_window.clear()
        self._vad_noise_floor = None
        self._vad_warmup.clear()
        self._vad_threshold = 0.0
        self._barge_speech_ms = 0
        self._barge_loud_ms = 0
        self._barge_preroll.clear()
        self._answered_at = 0.0
        self._opening_pending = True
        self._farewell = False
        self._last_recv_at = 0.0
        self._reset_stats()
        self.stop_keepalive()
        self.stop_watchdog()

    def _clear_queue(self) -> None:
        self._pending_frames.clear()
        self._remainder = b""
        self._force_burst = False
        self._playback = {"start": 0.0, "dur": 0.0}

    def mute(self) -> None:
        self._muted = True
        self._clear_queue()
        self.stop_keepalive()

    def unmute(self) -> None:
        self._muted = False

    def flush(self) -> None:
        self._clear_queue()

    def send_pcm(self, pcm16: bytes, *, force: bool = False) -> None:
        """Queue 8kHz s16le mono audio for the peer; `force` speaks even while the AI is muted (human takeover)."""
        if not pcm16 or (self._muted and not force):
            return
        dlg = self.ua.dialog
        if not dlg or not self.transport:
            return
        if not force and self.ua.media_transport == "hybrid" and dlg.call_uuid in self.ua.state.active_media_streams:
            return  # the media rides on the live WS stream, not on this socket
        if force:
            self._force_burst = True
        now = time.monotonic()
        added = len(pcm16) / float(PCM_RATE * 2)
        if not self._pending_frames and not self._remainder:
            self._playback = {"start": now, "dur": added}
        else:
            # The new audio plays after what is queued already: the window covers the whole line, so its progress
            # never reads 100% while audio is still on the air
            queued = (len(self._pending_frames) * RTP_PACKET_SAMPLES + len(self._remainder)) / float(PCM_RATE)
            before = self._playback["dur"] or queued
            self._playback = {"start": now - (before - queued), "dur": before + added}
        codec = dlg.codec or "pcma"
        encoded = pcmu_encode(pcm16) if codec == "pcmu" else pcma_encode(pcm16)
        buf = self._remainder + encoded
        usable = len(buf) - (len(buf) % RTP_PACKET_SAMPLES)
        self._remainder = buf[usable:]
        for pos in range(0, usable, RTP_PACKET_SAMPLES):
            if len(self._pending_frames) >= MAX_RTP_QUEUED_PACKETS:
                self._pending_frames.pop(0)
            self._pending_frames.append(buf[pos : pos + RTP_PACKET_SAMPLES])
        self._ensure_sender()

    def _ensure_sender(self) -> None:
        if self._sender_task is None or self._sender_task.done():
            self._sender_task = asyncio.create_task(self._sender_loop())

    def start_stream(self) -> None:
        """From the answer on, our RTP never stops: the pacer sends a silence frame whenever the queue is empty,
        so the peer's NAT binding, jitter buffer and symmetric-RTP learning see one continuous stream."""
        if self._muted or self.ua.dialog is None or not self.ua.dialog.answered:
            return
        if self.ua.media_transport == "hybrid" and self.ua.dialog.call_uuid in self.ua.state.active_media_streams:
            return  # the media rides on the live WS stream, not on this socket
        self.stop_keepalive()
        self._ensure_sender()

    @staticmethod
    def _silence_frame(codec: str | None) -> bytes:
        return bytes([0xFF if (codec or "pcmu") == "pcmu" else 0xD5]) * RTP_PACKET_SAMPLES

    def is_busy(self) -> bool:
        """A customer utterance is being collected or processed (the call guards must not talk over it)."""
        return self._turn_open or bool(self._queued_utterance) or bool(self._turn_task and not self._turn_task.done())

    async def wait_drained(self, timeout: float) -> None:
        """Wait until every queued speech frame has left, the timeout passes, or it is clear nothing will send them."""
        deadline = time.monotonic() + timeout
        stalled_since = 0.0
        while self._pending_frames and time.monotonic() < deadline:
            if self._sender_task is None or self._sender_task.done():
                # The pacer is not running (no remote address yet, or it stopped): start it, but do not sit out the
                # whole timeout on frames that cannot leave
                self._ensure_sender()
                stalled_since = stalled_since or time.monotonic()
                if time.monotonic() - stalled_since > 2.0:
                    log.warning("[%s] %d queued frames cannot be sent, giving up on them", self.ua.name, len(self._pending_frames))
                    self._pending_frames.clear()
                    return
            else:
                stalled_since = 0.0
            await asyncio.sleep(0.1)

    def _send_frame(self, frame: bytes, remote: tuple[str, int], *, marker: bool) -> None:
        codec = (self.ua.dialog.codec if self.ua.dialog else None) or "pcma"
        pt = SIP_CODEC_PT.get(codec, 0)
        now = time.monotonic()
        # The RTP clock counts samples, not wall-clock time: a 20 ms packet is always 160 ticks. After a silence
        # gap it skips the elapsed time in whole packets, so the peer's jitter buffer sees a clean new talkspurt.
        if self._last_sent_at > 0.0:
            gap = now - self._last_sent_at
            self._rtp_clock += (
                max(RTP_PACKET_SAMPLES, int(round(gap * PCM_RATE / RTP_PACKET_SAMPLES)) * RTP_PACKET_SAMPLES)
                if gap > 0.2
                else RTP_PACKET_SAMPLES
            )
        ts = (self._ts_base + self._rtp_clock) & 0xFFFFFFFF
        hdr = struct.pack("!BBHII", 0x80, (0x80 | pt) if marker else pt, self.seq, ts, self.ssrc)
        with contextlib.suppress(OSError):
            self.transport.sendto(hdr + frame, remote)  # type: ignore[union-attr]
        self.seq = (self.seq + 1) & 0xFFFF
        self._last_sent_at = now
        self.stats["outPackets"] += 1
        self.stats["outBytes"] += 12 + len(frame)

    async def _sender_loop(self) -> None:
        """The 20 ms pacer. After the answer it runs for the whole call: an empty queue sends a silence frame."""
        loop = asyncio.get_running_loop()
        next_tick = loop.time()
        try:
            while self.transport and self.ua.dialog and not self.ua.dialog.ending and (self._force_burst or not self._muted):
                dlg = self.ua.dialog
                remote = dlg.remote_rtp or dlg.early_remote_rtp
                if not remote:
                    self._force_burst = False
                    break
                if self._pending_frames:
                    frame = self._pending_frames.pop(0)
                    # Marker bit on the first packet of a talkspurt (after >=200ms without our speech)
                    gap = time.monotonic() - self._speech_sent_at if self._speech_sent_at else 1.0
                    if gap > 0.2:
                        self._speech_started_at = time.monotonic()
                        self._opening_pending = False  # the greeting is on the line: the opening gate opens
                    self._send_frame(frame, remote, marker=(gap > 0.2))
                    self._speech_sent_at = time.monotonic()
                elif dlg.answered and not self._muted:
                    self._send_frame(self._silence_frame(dlg.codec), remote, marker=False)
                else:
                    break  # before the answer there is nothing to stream; idle keepalive frames cover that
                next_tick += RTP_PACKET_INTERVAL
                sleep_s = next_tick - loop.time()
                if sleep_s > 0:
                    await asyncio.sleep(sleep_s)
                else:
                    next_tick = loop.time()
        except asyncio.CancelledError:
            pass

    def start_keepalive(self) -> None:
        """Idle-time silence frames so NAT pinholes and the peer's symmetric-RTP learning never go stale."""
        if self.ua.rtp_keepalive_sec <= 0 or self._muted:
            return
        if self._keepalive_task is None or self._keepalive_task.done():
            self._keepalive_task = asyncio.create_task(self._keepalive_loop())

    def stop_keepalive(self) -> None:
        task = self._keepalive_task
        self._keepalive_task = None
        if task and not task.done():
            task.cancel()

    async def _keepalive_loop(self) -> None:
        """Idle silence frames: they keep the NAT pinhole open and let the peer learn where our RTP really comes from.

        Before the answer they only go to a known early-media address (183 progress with SDP).
        """
        try:
            while self.transport and self.ua.dialog and not self.ua.dialog.ending and not self._muted:
                dlg = self.ua.dialog
                remote = dlg.remote_rtp if dlg.answered else dlg.early_remote_rtp
                idle_s = time.monotonic() - self._last_sent_at
                if remote and not self._pending_frames and idle_s >= self.ua.rtp_keepalive_sec:
                    silence = bytes([0xFF if (dlg.codec or "pcmu") == "pcmu" else 0xD5]) * RTP_PACKET_SAMPLES
                    self._send_frame(silence, remote, marker=False)
                await asyncio.sleep(min(0.5, max(0.1, self.ua.rtp_keepalive_sec / 4)))
        except asyncio.CancelledError:
            pass

    def note_answered(self) -> None:
        """The call is up: start the liveness clock and the dead-call watchdog."""
        self._last_recv_at = time.monotonic()
        self._answered_at = self._last_recv_at
        self.start_watchdog()

    def start_watchdog(self) -> None:
        if self.ua.rtp_inactivity_sec <= 0:
            return
        if self._watchdog_task is None or self._watchdog_task.done():
            self._watchdog_task = asyncio.create_task(self._watchdog_loop())

    def stop_watchdog(self) -> None:
        task = self._watchdog_task
        self._watchdog_task = None
        if task and not task.done():
            task.cancel()

    async def _watchdog_loop(self) -> None:
        """A peer that vanished without a BYE (common behind NAT) shows up as RTP simply stopping."""
        dlg = self.ua.dialog
        try:
            while self.transport and dlg is not None and self.ua.dialog is dlg and dlg.answered and not dlg.ending:
                await asyncio.sleep(1.0)
                idle = time.monotonic() - self._last_recv_at
                if self._last_recv_at > 0.0 and idle >= self.ua.rtp_inactivity_sec:
                    log.warning("[%s] no RTP from the peer for %ds, call %s is dead", self.ua.name, int(idle), dlg.call_uuid)
                    await self.ua.on_media_timeout(dlg.call_uuid)
                    return
        except asyncio.CancelledError:
            pass

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        dlg = self.ua.dialog
        if not dlg or dlg.ending:
            return
        parsed = parse_rtp(data)
        if parsed is None:
            return
        pt, _, payload = parsed
        if not dlg.answered:
            # Early media (183): only remember where the peer streams from; never ASR ringback
            if not dlg.rtp_peer_learned:
                dlg.early_remote_rtp = addr
            return
        if not dlg.rtp_peer_learned:
            # Symmetric RTP: the SDP address may be private or NAT-mangled, so lock onto the real source once
            dlg.rtp_peer_learned = True
            if dlg.remote_rtp != addr:
                log.info("[%s] RTP peer learned from source %s:%s (SDP said %s)", self.ua.name, addr[0], addr[1], dlg.remote_rtp)
                dlg.remote_rtp = addr
                self.start_stream()  # the SDP carried no usable address: the stream could only start now
        elif tuple(dlg.remote_rtp or ()) != addr:
            self.stats["droppedOtherSource"] += 1
            return
        # Any packet from the peer proves the call is alive, whatever it carries (speech, comfort noise, DTMF)
        self._last_recv_at = time.monotonic()
        self.stats["inPackets"] += 1
        self.stats["inBytes"] += len(data)
        if pt not in (0, 8) or not payload:
            return
        pcm16 = pcmu_decode(payload) if pt == 0 else pcma_decode(payload)
        # In hybrid mode, if a live WS stream is attached for this call, avoid duplicate ASR processing
        if self.ua.media_transport == "hybrid" and dlg.call_uuid in self.ua.state.active_media_streams:
            return
        self.ua.call_executor.append_uplink_pcm(dlg.call_uuid, pcm16)
        if len(pcm16) != RTP_FRAME_BYTES:
            # Some peers send 30/40/60 ms packets; the VAD counts whole 20 ms frames, so cut inbound audio to that
            self._rx_carry.extend(pcm16)
            whole = len(self._rx_carry) - (len(self._rx_carry) % RTP_FRAME_BYTES)
            pcm16 = bytes(self._rx_carry[:whole])
            del self._rx_carry[:whole]
        for pos in range(0, len(pcm16), RTP_FRAME_BYTES):
            self._ingest_vad(dlg.call_uuid, pcm16[pos : pos + RTP_FRAME_BYTES])

    def _vad_settings(self) -> tuple[int, int]:
        """(threshold floor, trailing silence ms) from the ASR engine settings; defaults follow aisip."""
        asr_cfg = self.ua.state.configs.get("asr") or {}
        floor = max(120, int(asr_cfg.get("vadEnergyThreshold") or 420))
        return floor, max(350, int(asr_cfg.get("vadSilenceMs") or VAD_SILENCE_MS))

    def _vad_decide(self, level: int, *, agent_playing: bool) -> bool:
        """Is this frame speech? Keeps the noise floor current; threshold = clamp(noise * factor + margin, floor, ceiling)."""
        asr_cfg = self.ua.state.configs.get("asr") or {}
        floor, _ = self._vad_settings()
        adaptive = asr_cfg.get("vadAdaptiveEnabled", True)
        if isinstance(adaptive, str):
            adaptive = adaptive.strip().lower() in ("1", "true", "yes", "on")
        # Our own echo would pollute the estimate, so the floor is only learned while we are silent
        if adaptive and not agent_playing:
            if self._vad_noise_floor is None:
                self._vad_warmup.append(int(level))
                if len(self._vad_warmup) >= VAD_WARMUP_FRAMES:
                    # Seed from the quiet samples only; a line that is loud throughout is seeded at the fixed floor
                    quiet = sorted(s for s in self._vad_warmup if s < floor)
                    seed = quiet or sorted(self._vad_warmup)
                    self._vad_noise_floor = float(min(seed[len(seed) // 2], floor))
            elif level < self._vad_threshold:
                self._vad_noise_floor = 0.98 * self._vad_noise_floor + 0.02 * level
        threshold = float(floor)
        if self._vad_noise_floor is not None:
            raw = self._vad_noise_floor * float(asr_cfg.get("vadNoiseFactor") or 2.5) + float(asr_cfg.get("vadNoiseMargin") or 150)
            threshold = min(max(raw, floor), float(asr_cfg.get("vadCeiling") or 3000))
        self._vad_threshold = threshold
        return level >= threshold

    def _agent_playing(self, now: float) -> bool:
        """Our speech is on the line, or its echo can still be coming back (the tail after our last packet)."""
        return bool(self._pending_frames) or (self._speech_sent_at > 0.0 and now < self._speech_sent_at + ECHO_TAIL_SEC)

    def _note_speech(self, call_uuid: str) -> None:
        """The customer really spoke: the runtime's silence guards restart from here."""
        with contextlib.suppress(Exception):
            self.ua.call_executor.note_customer_speech(call_uuid)

    def _ingest_vad(self, call_uuid: str, pcm16: bytes) -> None:
        now = time.monotonic()
        agent_playing = self._agent_playing(now)
        level = pcm16_rms(pcm16)
        speaking = self._vad_decide(level, agent_playing=agent_playing)

        if self._opening_pending:
            # Opening gate: before the greeting is on the line, the click of answering and early-media noise must not
            # become a turn (they were heard as "嗯" and triggered a node ahead of the greeting)
            if now < self._answered_at + OPENING_GATE_MAX_SEC:
                return
            self._opening_pending = False

        if agent_playing and not self._turn_open:
            # Our line is playing and the customer has not got a turn yet: only a sustained voice opens one
            self._gate_barge_in(call_uuid, pcm16, speaking, level, now)
            return

        # A turn that is already open is fed like any other, whether or not our line is still playing: that way a
        # customer who spoke during a line the script does not let them cut is still heard once they pause
        _, silence_ms = self._vad_settings()
        if speaking:
            self._vad_silence_ms = 0
            if self._turn_open:
                self._vad_buf.extend(pcm16)
            else:
                if not self._onset_buf and self._vad_preroll:
                    quiet_line = self._vad_noise_floor is None or self._vad_noise_floor < 80.0
                    if quiet_line and any(pcm16_rms(pre) >= 40 for pre in self._vad_preroll):
                        for pre in self._vad_preroll:
                            self._onset_buf.extend(pre)
                    self._vad_preroll.clear()
                self._onset_buf.extend(pcm16)
                self._onset_window.append(20)
                if sum(self._onset_window) >= VAD_ONSET_MS:
                    self._turn_open = True
                    self._turn_started_at = now
                    self._vad_buf.extend(self._onset_buf)
                    self._onset_buf.clear()
                    self._note_speech(call_uuid)
        elif self._turn_open:
            self._vad_buf.extend(pcm16)
            self._vad_silence_ms += 20
            if self._vad_silence_ms >= silence_ms:
                self._dispatch_utterance(call_uuid)
        else:
            # A click or a short blip never reaches the onset threshold; it is dropped after a pause
            self._onset_window.append(0)
            self._vad_silence_ms += 20
            if self._vad_silence_ms >= VAD_ONSET_HOLD_MS:
                self._onset_buf.clear()
            if not self._onset_buf:
                self._vad_preroll.append(pcm16)

        if self._turn_open and len(self._vad_buf) >= PCM_RATE * 2 * VAD_MAX_TURN_SEC:
            self._dispatch_utterance(call_uuid)  # one turn never runs longer than the cap

    def _gate_barge_in(self, call_uuid: str, pcm16: bytes, speaking: bool, level: int, now: float) -> None:
        """While our line is playing, only a sustained voice counts as a barge-in; echo and noise never reach ASR."""
        played_ms = (now - self._speech_started_at) * 1000.0 if self._speech_started_at else 1e9
        if speaking:
            self._barge_speech_ms += 20
            if level >= self._vad_threshold * BARGE_IN_LOUD_FACTOR:
                self._barge_loud_ms += 20
            self._barge_preroll.extend(pcm16)
            limit = PCM_RATE * 2 * BARGE_PREROLL_SEC
            if len(self._barge_preroll) > limit:
                del self._barge_preroll[: len(self._barge_preroll) - limit]
        else:
            self._barge_speech_ms = 0
            self._barge_loud_ms = 0
            self._barge_preroll.clear()
        # A loud voice interrupts after 160ms; a voice barely over the threshold must last 420ms
        need_ms = BARGE_IN_SPEECH_MS if self._barge_loud_ms >= BARGE_IN_SPEECH_MS else BARGE_IN_WEAK_SPEECH_MS
        if played_ms < BARGE_IN_GRACE_MS or self._barge_speech_ms < need_ms:
            return
        lead = bytes(self._barge_preroll)
        self._barge_speech_ms = 0
        self._barge_loud_ms = 0
        self._barge_preroll.clear()
        if self._pending_frames and not self._farewell and not self._muted and self._may_cut_now():
            # (muted = a human agent holds the line: their words are never cut by the customer's voice)
            log.info(
                "[%s] caller barged in after %.0fms of our line and cut it (voice %dms, level %d / threshold %.0f, %s)",
                self.ua.name, played_ms, need_ms, level, self._vad_threshold,
                "loud" if need_ms == BARGE_IN_SPEECH_MS else "weak",
            )
            self.flush()
        # Otherwise the line plays on and the customer's words only open a turn: the dialogue engine then applies
        # the node's interrupt policy to them (it may answer and cut the line, or drop them and let the line finish)
        self._vad_buf.extend(lead)
        if not self._turn_open:
            self._turn_open = True
            self._turn_started_at = now
            self._vad_silence_ms = 0
            self._note_speech(call_uuid)

    def _predates_line(self, started_at: float) -> bool:
        """Was the customer already talking when the line that is on the air now began? Such a turn is no
        interruption of that line: it is answered at once instead of being dropped as an early one."""
        return started_at > 0.0 and self._playback["dur"] > 0.0 and started_at <= self._playback["start"]

    def _may_cut_now(self) -> bool:
        """Does the script let the customer cut the line that is playing? (the node's “允许打断” and “打断进度”)"""
        policy = getattr(self.ua.call_executor, "interrupt_policy", None)
        if policy is None:
            return True
        dlg = self.ua.dialog
        try:
            allowed, needed_pct = policy(dlg.call_uuid)
        except Exception:  # noqa: BLE001
            return True  # nothing is known about the line: behave as before, cut on a sustained voice
        return bool(allowed) and self._playback_status()[1] >= int(needed_pct)

    def _dispatch_utterance(self, call_uuid: str) -> None:
        utt = bytes(self._vad_buf)
        self._vad_buf.clear()
        self._turn_open = False
        self._onset_buf.clear()
        self._onset_window.clear()
        self._vad_silence_ms = 0
        started_at = self._turn_started_at
        self._turn_started_at = 0.0
        if self._turn_task is not None and not self._turn_task.done():
            # A turn is still being processed (ASR + engine + TTS): keep this speech for the next turn
            self._queued_utterance.extend(utt)
            self._queued_started_at = min(self._queued_started_at or started_at, started_at)
            limit = PCM_RATE * 2 * 10  # at most 10s waits for the current turn
            if len(self._queued_utterance) > limit:
                del self._queued_utterance[: len(self._queued_utterance) - limit]
            return
        self._start_turn(call_uuid, utt, pre_line=self._predates_line(started_at))

    def _start_turn(self, call_uuid: str, pcm16: bytes, *, pre_line: bool = False) -> None:
        epoch_fn = getattr(self.ua.call_executor, "current_turn_epoch", None)
        turn_epoch = epoch_fn(call_uuid) if callable(epoch_fn) else None
        utt_id = f"sip-{uuid.uuid4().hex[:12]}"
        self._turn_task = asyncio.create_task(
            self._process_utterance(call_uuid, pcm16, pre_line=pre_line, turn_epoch=turn_epoch, utterance_id=utt_id)
        )

    def _playback_status(self) -> tuple[bool, int]:
        dur = self._playback["dur"]
        if dur <= 0.0:
            return False, 100
        elapsed = time.monotonic() - self._playback["start"]
        if elapsed >= dur:
            return False, 100
        return True, max(0, min(100, int((elapsed / dur) * 100)))

    async def _process_utterance(
        self,
        call_uuid: str,
        pcm16: bytes,
        *,
        pre_line: bool = False,
        turn_epoch: int | None = None,
        utterance_id: str | None = None,
    ) -> None:
        dlg = self.ua.dialog
        if not dlg or dlg.call_uuid != call_uuid:
            return
        try:
            asr_cfg = self.ua.state.configs.get("asr") or {}
            http_client = self.ua.http_client_getter() if self.ua.http_client_getter else None
            text = await transcribe_pcm16(pcm16, asr_cfg, http_client=http_client)
            if not text or self.ua.dialog is not dlg or dlg.ending:
                return
            ai_speaking, playback_pct = self._playback_status()
            if ai_speaking and pre_line and not self._muted:
                # The customer was already talking when this line started, so it is not an interruption of it:
                # answer them now rather than after the line, and never drop them as an early interruption.
                # (muted = a human agent holds the line: what is playing is their speech, and it is never cut)
                self.flush()
                ai_speaking = False
            # Same engine path as the WS media gateway: the real caller's audio is already recorded upstream
            res = await self.ua.call_executor.control_call(
                call_uuid,
                "customer_say",
                text,
                record_customer_tts=False,
                ai_speaking=ai_speaking,
                playback_progress_pct=playback_pct,
                client_epoch=turn_epoch,
                utterance_id=utterance_id,
            )
            if res.get("mutedByHandover") or not res.get("ok"):
                return
            engine = res.get("engineResult") or {}
            dropped = bool((engine.get("decisionTrace") or {}).get("dropped"))
            reply_pcm = res.get("_replyPcm") or b""
            if reply_pcm and not dropped:
                if ai_speaking and not self._muted:
                    self.flush()  # accepted barge-in: cut the current playback before answering
                self.send_pcm(reply_pcm)
            if engine.get("callEnded"):
                # The farewell plays to the end (never cut by a barge-in), then a short window for a last word
                self._farewell = True
                await self.wait_drained(END_GRACE_PLAYBACK_CAP)
                if reply_pcm:
                    await asyncio.sleep(END_GRACE_SECONDS)
                await self.ua.hangup(call_uuid)
        except asyncio.CancelledError:
            raise
        except KeyError:
            pass  # session already cleaned up elsewhere
        except Exception as exc:  # noqa: BLE001
            log.warning("[%s] RTP utterance handling error: %s", self.ua.name, exc.__class__.__name__)
        finally:
            if self._queued_utterance:
                queued = bytes(self._queued_utterance)
                self._queued_utterance.clear()
                started_at = self._queued_started_at
                self._queued_started_at = 0.0
                dlg = self.ua.dialog
                if dlg is not None and dlg.call_uuid == call_uuid and not dlg.ending:
                    # Speech that piled up while the previous turn was handled predates the line on the air only if
                    # it really began before that line did. A line the script will not let the customer cut can be
                    # the one still playing, and then these words are an interruption attempt like any other
                    self._start_turn(call_uuid, queued, pre_line=self._predates_line(started_at))

    async def stop(self) -> None:
        self.mute()
        self.stop_watchdog()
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
    """One registered SIP account. It carries a single call at a time (one dialog, one RTP socket)."""

    def __init__(
        self,
        line_cfg: dict[str, Any],
        *,
        state: Any,
        call_executor: Any,
        inbound_resolver: InboundResolverFn | None = None,
        http_client_getter: Callable[[], Any] | None = None,
    ) -> None:
        sip_cfg = (getattr(state, "configs", None) or {}).get("sip") or {}
        sip_cfg = sip_cfg if isinstance(sip_cfg, dict) else {}
        self.sip_cfg = sip_cfg
        self.line_cfg = dict(line_cfg or {})
        self.line_id = int(self.line_cfg.get("id") or 0)
        self.name = str(self.line_cfg.get("name") or f"line-{self.line_id}")
        self.media_transport = str(self.line_cfg.get("mediaTransport") or "rtp").strip().lower()
        self.dial_mode = str(self.line_cfg.get("dialMode") or "sim").strip().lower()
        self.server_host, self.server_port = self.resolve_endpoint(self.line_cfg, sip_cfg)
        self.username = str(self.line_cfg.get("username") or "").strip()
        self.password = str(self.line_cfg.get("password") or "")
        self.ws_ext = str(self.line_cfg.get("wsExt") or self.username).strip()
        self.codec = str(self.line_cfg.get("codec") or sip_cfg.get("codec") or "pcmu").strip().lower()
        if self.codec not in ("pcma", "pcmu"):
            self.codec = "pcmu"
        self.rtp_port_start, self.rtp_port_end = self.resolve_rtp_range(sip_cfg)
        # Advertised address precedence: env override > manual advertiseHost (auto-detect off) > detected / learned
        auto = sip_cfg.get("autoAdvertise", True)
        if isinstance(auto, str):
            auto = auto.strip().lower() in ("1", "true", "yes", "on")
        manual = str(sip_cfg.get("advertiseHost") or "").strip()
        self.fixed_advertise = os.getenv("AICALL_SIP_ADVERTISE_HOST", "").strip() or (manual if manual and not auto else "")
        self.rtp_keepalive_sec = _env_float("AICALL_SIP_RTP_KEEPALIVE", DEFAULT_RTP_KEEPALIVE)
        self.invite_timeout = _env_float("AICALL_SIP_INVITE_TIMEOUT", DEFAULT_INVITE_TIMEOUT)
        self.register_timeout_sec = _env_float("AICALL_SIP_REGISTER_TIMEOUT", DEFAULT_REGISTER_TIMEOUT)
        self.rtp_inactivity_sec = _env_float("AICALL_SIP_RTP_INACTIVITY", RTP_INACTIVITY_TIMEOUT)
        self.session_refresh_min = _env_float("AICALL_SIP_SESSION_REFRESH_MIN", 45.0)

        self.state = state
        self.call_executor = call_executor
        self.inbound_resolver = inbound_resolver
        self.http_client_getter = http_client_getter

        self.server: tuple[str, int] = (self.server_host, self.server_port)
        self.advertise_host = self.fixed_advertise or "127.0.0.1"
        self.advertise_port = 0  # port the server observed for us (rport); 0 = use the local port
        self.public_addr = ""  # host:port the server observed for us (Via received/rport); NAT diagnostics
        self.local_port = 0
        self.rtp_port = 0

        self.transport: asyncio.DatagramTransport | None = None
        self.rtp: SipRtpProtocol | None = None
        self.dialog: SipDialog | None = None
        self._late: OrderedDict[str, tuple[SipDialog, float]] = OrderedDict()  # torn-down dialogs, kept for late 200 OK / BYE auth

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
        self._sdp_session = random.randrange(2**30)
        self._sdp_version = 0

        self._tx: dict[str, _PendingTx] = {}
        self._tx_task: asyncio.Task | None = None
        self._rx_queue: asyncio.Queue[tuple[bytes, tuple[str, int]]] = asyncio.Queue(maxsize=MAX_RX_QUEUE)
        self._rx_dropped = 0
        self._rx_task: asyncio.Task | None = None
        self._nonce_counts: OrderedDict[str, int] = OrderedDict()
        self._bg: set[asyncio.Task] = set()  # control-plane notifications and media start-up kept off the SIP receive path
        self._inbound_pending: dict[str, dict[str, Any]] = {}  # inbound INVITEs waiting for a session to be matched

        self._refresh_task: asyncio.Task | None = None
        self._timeout_task: asyncio.Task | None = None
        self._session_task: asyncio.Task | None = None
        self._stopped = False
        # Frozen at construction: a later reconcile compares against this, so in-place config edits are detected
        self._signature = self.signature_of(self.line_cfg, sip_cfg)

    # ---------- configuration ----------

    @staticmethod
    def resolve_endpoint(line_cfg: dict[str, Any], sip_cfg: dict[str, Any] | None) -> tuple[str, int]:
        """(host, port) of the SIP server: per-line values, else the global SIP defaults."""
        host = str(line_cfg.get("sipServer") or "").strip()
        if host:
            return host, int(line_cfg.get("sipPort") or 5060)
        g = sip_cfg or {}
        return str(g.get("serverHost") or "").strip(), int(g.get("serverPort") or 5060)

    @staticmethod
    def resolve_rtp_range(sip_cfg: dict[str, Any] | None) -> tuple[int, int]:
        start = int((sip_cfg or {}).get("rtpPortStart") or 20000)
        end = int((sip_cfg or {}).get("rtpPortEnd") or 20998)
        start = max(1024, start + (start % 2))          # RTP ports are even (RTCP = +1)
        end = max(1024, end - (end % 2))
        if end < start:
            end = start + 198
        return start, end

    def config_signature(self) -> tuple[Any, ...]:
        return self._signature

    @staticmethod
    def signature_of(line_cfg: dict[str, Any], sip_cfg: dict[str, Any] | None) -> tuple[Any, ...]:
        """Everything that requires tearing the agent down and re-registering when it changes."""
        host, port = SipLineAgent.resolve_endpoint(line_cfg, sip_cfg)
        g = sip_cfg or {}
        rtp_start, rtp_end = SipLineAgent.resolve_rtp_range(g)
        return (
            host,
            port,
            str(line_cfg.get("username") or "").strip(),
            str(line_cfg.get("password") or ""),
            str(line_cfg.get("mediaTransport") or "rtp").strip().lower(),
            str(line_cfg.get("dialMode") or "sim").strip().lower(),
            str(line_cfg.get("codec") or g.get("codec") or "pcmu").strip().lower(),
            str(g.get("advertiseHost") or "").strip(),
            bool(g.get("autoAdvertise", True)),
            rtp_start,
            rtp_end,
        )

    @staticmethod
    def _user_agent() -> str:
        return os.getenv("SIP_USER_AGENT", "MicroSIP 4.2.3")

    def _branch(self) -> str:
        return "z9hG4bK" + secrets.token_hex(8)

    def _tag(self) -> str:
        return secrets.token_hex(6)

    def _contact(self) -> str:
        return f"<sip:{self.username}@{self.advertise_host}:{self.advertise_port or self.local_port}>"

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

    # ---------- registration ----------

    def _register_uri(self) -> str:
        return f"sip:{self.server_host}:{self.server_port}" if self.server_port != 5060 else f"sip:{self.server_host}"

    def _digest_auth(self, challenge: str, method: str, uri: str) -> str:
        """Digest credentials for the challenge, with a per-nonce count (servers that track nc reject reuse)."""
        m = re.search(r'nonce\s*=\s*(?:"([^"]+)"|([^,\s]+))', challenge or "")
        nonce = ((m.group(1) or m.group(2) or "") if m else "").strip()
        nc_int = self._nonce_counts.get(nonce, 0) + 1
        self._nonce_counts[nonce] = nc_int
        self._nonce_counts.move_to_end(nonce)
        while len(self._nonce_counts) > MAX_NONCE_TRACKED:
            self._nonce_counts.popitem(last=False)
        return digest_authorization(challenge, self.username, self.password, method, uri, nc=f"{nc_int:08x}")

    def _build_register_packet(self, authorization: str | None = None, expires: int = 300) -> tuple[bytes, str]:
        branch = self._branch()
        headers: dict[str, str] = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={branch};rport",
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
        return self._build_request("REGISTER", self._register_uri(), headers), branch

    def _send_register(self, authorization: str | None = None, expires: int = 300) -> None:
        if not self.transport or self._stopped:
            return
        packet, branch = self._build_register_packet(authorization=authorization, expires=expires)
        self._send_request(packet, "REGISTER", branch, self.register_call_id, self.server, timeout=SIP_TX_TIMEOUT)
        log.info("[%s] SIP REGISTER sent to %s:%s as %s (expires=%s)", self.name, self.server[0], self.server[1], self.username, expires)
        if expires > 0:
            self._register_attempt += 1
            self._cancel_timeout_task()
            self._timeout_task = asyncio.create_task(self._register_timeout(self._register_attempt))

    def _cancel_timeout_task(self) -> None:
        task = self._timeout_task
        self._timeout_task = None
        if task and not task.done():
            task.cancel()

    async def _register_timeout(self, attempt: int) -> None:
        try:
            await asyncio.sleep(self.register_timeout_sec)
            if self._stopped or attempt != self._register_attempt or self.registered:
                return
            self.registered = False
            self.sip_status = "timeout"
            self.sip_error = f"SIP 注册超时（{self.register_timeout_sec:g} 秒内未收到服务器响应）"
            log.warning("[%s] %s", self.name, self.sip_error)
        except asyncio.CancelledError:
            pass

    async def _refresh_loop(self) -> None:
        """Keep the registration alive: NAT UDP mappings and the registrar binding both expire quickly."""
        try:
            while not self._stopped:
                await asyncio.sleep(self._refresh_interval)
                if self._stopped or not self.transport:
                    continue
                if self.register_challenge:
                    self._send_register(authorization=self._digest_auth(self.register_challenge, "REGISTER", self._register_uri()))
                else:
                    self._send_register()
        except asyncio.CancelledError:
            pass

    # ---------- transport ----------

    def _send_request(
        self,
        packet: bytes,
        method: str,
        branch: str,
        call_id: str,
        addr: tuple[str, int],
        *,
        timeout: float | None = None,
        on_timeout: Callable[[SipDialog | None], Awaitable[None]] | None = None,
        dialog: SipDialog | None = None,
    ) -> None:
        """Send a request and keep retransmitting it over UDP until its response or the deadline."""
        if not self.transport or self._stopped:
            return
        if timeout is None:
            timeout = SIP_TX_TIMEOUT
        now = time.monotonic()
        key = _tx_key(branch, method)
        self._tx[key] = _PendingTx(
            packet, addr, method, branch, call_id, now + SIP_T1, SIP_T1, now + timeout, now,
            on_timeout=on_timeout, dialog=dialog,
        )
        with contextlib.suppress(OSError):
            self.transport.sendto(packet, addr)
        if self._tx_task is None or self._tx_task.done():
            self._tx_task = asyncio.create_task(self._tx_loop())

    async def _tx_loop(self) -> None:
        """RFC 3261 timers E/F: double the interval up to T2 and give up at the transaction deadline."""
        try:
            while not self._stopped:
                await asyncio.sleep(0.1 if self._tx else 0.5)
                now = time.monotonic()
                for branch, tx in list(self._tx.items()):
                    if now >= tx.deadline:
                        self._tx.pop(branch, None)
                        if tx.method in ("BYE", "CANCEL") and tx.on_timeout is None:
                            log.warning(
                                "[%s] no response to %s within %.0fs (callId=%s)",
                                self.name, tx.method, tx.deadline - tx.created_at, tx.call_id,
                            )
                        if tx.on_timeout is not None:
                            await tx.on_timeout(tx.dialog)
                    elif not tx.provisional_seen and now >= tx.next_at and self.transport:
                        tx.interval = min(tx.interval * 2, SIP_T2)
                        tx.next_at = now + tx.interval
                        with contextlib.suppress(OSError):
                            self.transport.sendto(tx.packet, tx.addr)
        except asyncio.CancelledError:
            pass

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
        try:
            infos = await loop.getaddrinfo(self.server_host, self.server_port, family=socket.AF_INET, type=socket.SOCK_DGRAM)
            if infos:
                self.server = (str(infos[0][4][0]), int(infos[0][4][1]))
        except OSError as exc:
            self.sip_status = "error"
            self.sip_error = f"无法解析 SIP 服务器地址 {self.server_host}: {exc}"
            log.warning("[%s] %s", self.name, self.sip_error)
            return

        if not self.fixed_advertise:
            self.advertise_host = _detect_local_ip(self.server[0], self.server[1])

        # Bind the SIP UDP socket (deterministic first choice per line, then scan, then OS-assigned)
        base = int(os.getenv("AICALL_SIP_PORT_START", "5080"))
        for port in list(range(base + (self.line_id % 40), base + 120)) + [0]:
            try:
                transport, _ = await loop.create_datagram_endpoint(lambda: self, local_addr=("0.0.0.0", port))
            except OSError as exc:
                if _is_addr_in_use(exc) and port != 0:
                    continue
                self.sip_status = "error"
                self.sip_error = f"SIP UDP 端口绑定失败: {exc}"
                log.warning("[%s] %s", self.name, self.sip_error)
                return
            self.transport = transport  # type: ignore[assignment]
            sockname = transport.get_extra_info("sockname")
            self.local_port = int(sockname[1]) if sockname else port
            break
        else:
            self.sip_status = "error"
            self.sip_error = "无可用 SIP UDP 端口"
            log.warning("[%s] %s", self.name, self.sip_error)
            return

        # Bind the RTP socket inside the configured port range (even port; RTCP would be +1)
        span = max(1, (self.rtp_port_end - self.rtp_port_start) // 2 + 1)
        preferred = self.rtp_port_start + ((max(self.line_id, 1) - 1) % span) * 2
        candidates = list(range(preferred, self.rtp_port_end + 1, 2)) + list(range(self.rtp_port_start, preferred, 2)) + [0]
        for rport in candidates:
            try:
                rtp_transport, rtp_proto = await loop.create_datagram_endpoint(lambda: SipRtpProtocol(self), local_addr=("0.0.0.0", rport))
            except OSError:
                continue
            self.rtp = rtp_proto  # type: ignore[assignment]
            rsock = rtp_transport.get_extra_info("sockname")
            self.rtp_port = int(rsock[1]) if rsock else rport
            break
        if self.rtp is None:
            await self._close_transport()
            self.sip_status = "error"
            self.sip_error = f"无可用 RTP UDP 端口（{self.rtp_port_start}-{self.rtp_port_end}）"
            log.warning("[%s] %s", self.name, self.sip_error)
            return

        self._rx_task = asyncio.create_task(self._rx_loop())
        if self._tx_task is None or self._tx_task.done():
            self._tx_task = asyncio.create_task(self._tx_loop())
        self.sip_status = "registering"
        self.sip_error = ""
        self._send_register()
        self._refresh_task = asyncio.create_task(self._refresh_loop())

    async def _close_transport(self) -> None:
        transport, self.transport = self.transport, None
        if transport:
            transport.abort()

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        if self._stopped:
            return
        try:
            self._rx_queue.put_nowait((data, addr))
        except asyncio.QueueFull:
            self._rx_dropped += 1  # a flood must not pile up behind the single receive loop

    def error_received(self, exc: Exception) -> None:
        log.debug("[%s] SIP socket error: %s", self.name, exc)

    def connection_lost(self, exc: Exception | None) -> None:
        self.transport = None

    async def _rx_loop(self) -> None:
        """SIP datagrams are handled strictly one at a time so state changes cannot interleave."""
        while not self._stopped:
            data, addr = await self._rx_queue.get()
            try:
                await self._handle_message(data, addr)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                log.warning("[%s] SIP message handling error: %s: %s", self.name, exc.__class__.__name__, exc)

    async def _handle_message(self, data: bytes, addr: tuple[str, int]) -> None:
        start, h, body = parse_sip_message(data)
        if not start:
            return
        if start.startswith("SIP/2.0 "):
            await self._handle_response(start, h, body, addr)
        else:
            await self._handle_request(start, h, body, addr)

    # ---------- responses from the network ----------

    async def _handle_response(self, start: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        code, reason = _parse_status(start)
        cseq_hdr = h.get("cseq", "")
        method = cseq_hdr.split()[-1].upper() if cseq_hdr else ""
        self.last_response_code = code
        if code == 0:
            return  # not a status line we can act on
        # Match the response to its client transaction (top Via branch) so retransmission stops
        branch = _via_branch(h.get("via", ""))
        tx = self._tx.get(_tx_key(branch, method)) if branch else None
        if tx is None and not branch and method:
            tx = next((t for t in self._tx.values() if t.method == method and t.call_id == h.get("call-id", "")), None)
        if tx is not None and tx.method == method:
            if 100 <= code < 200:
                tx.provisional_seen = True
                if method == "INVITE" and tx.dialog is not None:
                    tx.dialog.provisional_seen = True
                    # Ring timeout from the first progress, but never later than invite_timeout after the INVITE itself
                    # (the control plane reaps unanswered calls 60s after they were placed)
                    now = time.monotonic()
                    tx.deadline = min(now + self.invite_timeout, tx.created_at + self.invite_timeout)
            else:
                self._tx.pop(_tx_key(tx.branch, tx.method), None)
        if method == "REGISTER":
            self._handle_register_response(code, h)
        elif method == "INVITE":
            await self._handle_outbound_invite_response(code, reason, h, body, addr)
        elif method == "BYE" and code in (401, 407):
            self._retry_bye_with_auth(code, h)
        elif method in ("BYE", "CANCEL", "UPDATE") and code >= 200:
            self._log_in_dialog_result(method, code, reason, h)

    def _log_in_dialog_result(self, method: str, code: int, reason: str, h: dict[str, str]) -> None:
        """The peer's verdict on our BYE/CANCEL/UPDATE: a BYE that is never accepted can leave the call billed."""
        entry = self._late.get(h.get("call-id", "").strip())
        who = f" (callUuid={entry[0].call_uuid})" if entry else ""
        if code < 300:
            log.info("[%s] %s -> %s %s%s", self.name, method, code, reason, who)
        else:
            log.warning("[%s] %s not accepted: %s %s%s", self.name, method, code, reason, who)

    def _handle_register_response(self, code: int, h: dict[str, str]) -> None:
        if code in (401, 407):
            challenge = h.get("proxy-authenticate") if code == 407 else h.get("www-authenticate")
            if not challenge:
                challenge = h.get("www-authenticate") or h.get("proxy-authenticate") or ""
            if self._last_register_authorized:
                self._register_auth_rejects += 1
                if self._register_auth_rejects >= 3:
                    self.registered = False
                    self.sip_status = "auth_failed"
                    self.sip_error = f"SIP 注册鉴权被拒 ({code})：请核对分机号「{self.username}」与 SIP 认证密码"
                    self._cancel_timeout_task()
                    log.warning("[%s] %s", self.name, self.sip_error)
                    return
            else:
                self._register_auth_rejects = 0
            if challenge:
                self.register_challenge = challenge
                self._register_auth_header_name = "Proxy-Authorization" if code == 407 else "Authorization"
                self._send_register(authorization=self._digest_auth(challenge, "REGISTER", self._register_uri()))
            return
        if 200 <= code < 300:
            self._cancel_timeout_task()
            was_registered = self.registered
            self.registered = True
            self._register_auth_rejects = 0
            self.sip_status = "registered"
            self.sip_error = ""
            self.registered_at = datetime.now(timezone.utc).isoformat()
            via_top = h.get("via", "").split("\r\n")[0]
            m_rec = re.search(r"received=([0-9.]+)", via_top)
            m_rport = re.search(r"rport=(\d+)", via_top)
            if m_rec:
                observed_port = m_rport.group(1) if m_rport else str(self.local_port)
                self.public_addr = f"{m_rec.group(1)}:{observed_port}"
                if not self.fixed_advertise:
                    # Behind NAT the server sees another address, and often another port: advertise what it saw so
                    # that in-dialog requests it originates (BYE, re-INVITE) can actually reach us
                    self.advertise_host = m_rec.group(1)
                    self.advertise_port = int(observed_port)
            if not was_registered:
                log.info("[%s] SIP registered: %s@%s:%s (public %s, local port %s)", self.name, self.username, self.server[0], self.server[1], self.public_addr or "unknown", self.local_port)
            return
        if code >= 400:
            self.registered = False
            self.sip_status = "error"
            self.sip_error = f"SIP 注册失败 ({code})"
            self._cancel_timeout_task()
            log.warning("[%s] %s", self.name, self.sip_error)

    # ---------- requests from the network ----------

    async def _handle_request(self, start: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        if start.startswith("OPTIONS "):
            self._respond(200, "OK", h, addr, extra={"Contact": self._contact(), "Allow": SIP_ALLOW_METHODS})
            return
        if start.startswith("INVITE "):
            await self._handle_inbound_invite(h, body, addr)
            return
        if start.startswith("BYE "):
            cid = h.get("call-id", "").strip()
            dlg = self.dialog
            if dlg is not None and dlg.sip_call_id == cid:
                self._respond(200, "OK", h, addr)
                log.info("[%s] peer hung up (BYE), callUuid=%s", self.name, dlg.call_uuid)
                await self._end_call(dlg, "对端挂断")
            else:
                self._respond(481, "Call/Transaction Does Not Exist", h, addr)
            return
        if start.startswith("CANCEL "):
            cid = h.get("call-id", "").strip()
            self._respond(200, "OK", h, addr)
            pending = self._inbound_pending.get(cid)
            if pending is not None:
                # The caller gave up while we were still matching a session: answer 487 once that finishes
                pending["cancelled"] = True
                return
            dlg = self.dialog
            if dlg is not None and dlg.sip_call_id == cid and not dlg.answered:
                self._respond(487, "Request Terminated", dlg.invite_headers or h, dlg.invite_addr or addr, to_tag=dlg.to_tag or None)
                log.info("[%s] peer cancelled the call (CANCEL), callUuid=%s", self.name, dlg.call_uuid)
                await self._end_call(dlg, "对端取消呼叫")
            return
        if start.startswith("UPDATE "):
            extra = {"Session-Expires": h["session-expires"]} if h.get("session-expires") else None
            self._respond(200, "OK", h, addr, extra=extra)
            return
        # ACK and unknown methods need no handling

    # ---------- call teardown ----------

    def _teardown_dialog(self, dlg: SipDialog) -> None:
        dlg.ending = True
        if self.dialog is dlg:
            self.dialog = None
        if self._session_task and not self._session_task.done():
            self._session_task.cancel()
        self._session_task = None
        if self.rtp:
            self.rtp.mute()
            self.rtp.stop_watchdog()
            log.info("[%s] call %s media stats: %s", self.name, dlg.call_uuid, self.rtp.stats)

    def _spawn_bg(self, coro: Awaitable[Any]) -> None:
        task = asyncio.create_task(coro)
        self._bg.add(task)
        task.add_done_callback(self._bg.discard)

    async def _notify_control_plane(self, call_uuid: str, reason: str, *, timeout: float = 20.0) -> None:
        """Release the runtime session and report call.ended (bounded: the control plane may be slow or away)."""
        with contextlib.suppress(Exception):
            await asyncio.wait_for(
                self.call_executor.control_call(call_uuid, "hangup", reason, notify_ended=True, end_reason=reason),
                timeout=timeout,
            )

    async def _end_call(self, dlg: SipDialog, reason: str) -> None:
        """The call is over from the wire's point of view: release the runtime session and tell the control plane."""
        self._teardown_dialog(dlg)
        self._remember_late(dlg)
        # Telling the control plane may involve HTTP retries, so it must not stall SIP message handling
        self._spawn_bg(self._notify_control_plane(dlg.call_uuid, reason))

    async def on_media_timeout(self, call_uuid: str) -> None:
        """RTP stopped arriving: the peer is gone even though its BYE never made it to us."""
        dlg = self.dialog
        if dlg is None or dlg.call_uuid != call_uuid or dlg.ending:
            return
        if self.transport and dlg.answered:
            packet, addr, branch = self._in_dialog_request("BYE", dlg)
            self._send_request(packet, "BYE", branch, dlg.sip_call_id, addr, timeout=4.0)
            log.info("[%s] BYE sent after the peer's media went silent (callUuid=%s)", self.name, call_uuid)
        await self._end_call(dlg, f"对端媒体中断（{int(self.rtp_inactivity_sec)} 秒未收到语音），通话已结束")

    def _remember_late(self, dlg: SipDialog) -> None:
        """Keep a torn-down dialog briefly: the callee may still answer (late 200 OK) or BYE may need auth."""
        now = time.monotonic()
        for cid, (_, exp) in list(self._late.items()):
            if exp <= now:
                self._late.pop(cid, None)
        self._late[dlg.sip_call_id] = (dlg, now + LATE_DIALOG_TTL)

    async def _fail_outbound(self, dlg: SipDialog, reason: str, *, cancel: bool = False) -> None:
        if cancel and self.transport and dlg.invite_branch:
            self._send_cancel(dlg)
        log.warning("[%s] outbound call failed: %s (callUuid=%s)", self.name, reason, dlg.call_uuid)
        await self._end_call(dlg, reason)

    def _send_cancel(self, dlg: SipDialog) -> None:
        packet = self._build_cancel_packet(dlg)
        self._send_request(packet, "CANCEL", dlg.invite_branch, dlg.sip_call_id, dlg.addr, timeout=SIP_TX_TIMEOUT)

    def request_hangup(self, call_uuid: str, reason: str, *, drain: bool = False) -> None:
        """End the call from the runtime side (call guards). drain=True lets queued audio play out before the BYE."""
        if drain and self.rtp is not None:
            self.rtp._farewell = True  # whatever is queued is the last thing said: it plays to the end
        self._spawn_bg(self._hangup_when_ready(call_uuid, reason, drain))

    async def _hangup_when_ready(self, call_uuid: str, reason: str, drain: bool) -> None:
        if drain and self.rtp is not None:
            await self.rtp.wait_drained(END_GRACE_PLAYBACK_CAP)
        dlg = self.dialog
        if dlg is not None and dlg.call_uuid == call_uuid and not dlg.ending:
            log.info("[%s] BYE after %s (callUuid=%s)", self.name, reason, call_uuid)
            await self.hangup(call_uuid)

    async def hangup(self, call_uuid: str) -> bool:
        """Release a call from our side (console hang-up or the dialogue reached its end node)."""
        dlg = self.dialog
        if dlg is None or dlg.call_uuid != call_uuid:
            return False
        if not dlg.answered and dlg.direction == "outbound" and not dlg.provisional_seen:
            # RFC 3261 9.1: a CANCEL only means something to a server that has started handling the INVITE,
            # so give the first provisional response a short moment to arrive
            give_up = time.monotonic() + 0.5
            while self.dialog is dlg and not dlg.answered and not dlg.provisional_seen and time.monotonic() < give_up:
                await asyncio.sleep(0.05)
            if self.dialog is not dlg:
                return True  # the call ended some other way while we waited; nothing is left to release
        self._teardown_dialog(dlg)
        self._remember_late(dlg)
        if not self.transport:
            return True
        if not dlg.answered and dlg.direction == "outbound":
            self._send_cancel(dlg)
            log.info("[%s] CANCEL sent (callUuid=%s)", self.name, call_uuid)
        else:
            packet, addr, branch = self._in_dialog_request("BYE", dlg)
            self._send_request(packet, "BYE", branch, dlg.sip_call_id, addr, timeout=SIP_TX_TIMEOUT)
            log.info("[%s] BYE sent (callUuid=%s)", self.name, call_uuid)
        return True

    def _retry_bye_with_auth(self, code: int, h: dict[str, str]) -> None:
        """A proxy may challenge in-dialog requests; answer it once for a BYE we already sent."""
        cid = h.get("call-id", "").strip()
        entry = self._late.get(cid)
        if entry is None:
            return
        dlg = entry[0]
        challenge = h.get("proxy-authenticate") if code == 407 else h.get("www-authenticate")
        if dlg.bye_auth_attempts >= 1 or not challenge:
            return
        dlg.bye_auth_attempts += 1
        hdr = "Proxy-Authorization" if code == 407 else "Authorization"
        # The digest must be computed over the Request-URI the BYE actually carries (Route set or remote target)
        packet, addr, branch = self._in_dialog_request(
            "BYE", dlg, extra_headers={hdr: self._digest_auth(challenge, "BYE", dlg.last_request_uri or dlg.remote_target)}
        )
        self._send_request(packet, "BYE", branch, cid, addr, timeout=SIP_TX_TIMEOUT)
        log.info("[%s] BYE resent with %s credentials", self.name, hdr)

    # ---------- outbound calls ----------

    async def dial_outbound(self, phone: str, call_uuid: str) -> str:
        """Start an outbound call; returns the SIP Call-ID. Raises RuntimeError when the line cannot dial."""
        if not self.transport or not self.registered:
            raise RuntimeError(f"SIP 线路「{self.name}」尚未注册成功（当前状态：{self.sip_status}），请先在线路管理中确认注册状态")
        if self.dialog is not None and not self.dialog.ending:
            raise RuntimeError(f"SIP 线路「{self.name}」正在通话中（每个 SIP 分机同一时间只支持 1 路通话）")
        if self.rtp is None:
            raise RuntimeError(f"SIP 线路「{self.name}」没有可用的 RTP 端口")
        clean_phone = re.sub(r"[\s\-()]", "", phone or "")
        if not clean_phone:
            raise RuntimeError("被叫号码为空")

        sip_cid = str(uuid.uuid4())
        self.dialog = SipDialog(
            call_uuid=call_uuid,
            sip_call_id=sip_cid,
            direction="outbound",
            addr=self.server,
            from_header=f"<sip:{self.username}@{self.server_host}>;tag={self._tag()}",
            to_header=f"<sip:{clean_phone}@{self.server_host}>",
            cseq=self.cseq,
            codec=self.codec,
            remote_target=f"sip:{clean_phone}@{self.server_host}:{self.server_port}",
        )
        self.rtp.reset_for_call()
        self.call_executor.bind_external_alias(call_uuid, sip_cid)
        self._send_invite(self.dialog)
        log.info("[%s] SIP INVITE -> %s (callUuid=%s, sipCallId=%s)", self.name, clean_phone, call_uuid, sip_cid)
        return sip_cid

    def _send_invite(self, dlg: SipDialog, *, extra_headers: dict[str, str] | None = None, refresh: bool = False) -> None:
        packet, addr, branch = self._in_dialog_request(
            "INVITE",
            dlg,
            body=self._sdp_offer(),
            content_type="application/sdp",
            extra_headers={**PJSIP_COMPAT_HEADERS, **(extra_headers or {})},
        )
        dlg.invite_branch = branch
        dlg.invite_cseq = dlg.cseq
        if refresh:
            self._send_request(packet, "INVITE", branch, dlg.sip_call_id, addr, on_timeout=self._on_session_refresh_timeout, dialog=dlg)
        else:
            self._send_request(packet, "INVITE", branch, dlg.sip_call_id, addr, on_timeout=self._on_invite_timeout, dialog=dlg)

    async def _handle_outbound_invite_response(self, code: int, reason: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        cid = h.get("call-id", "").strip()
        dlg = self.dialog
        if dlg is None or dlg.sip_call_id != cid or dlg.ending:
            if 200 <= code < 300:
                self._release_answered_orphan(h, cid)
            elif code >= 300 and cid in self._late:
                # Final response for an INVITE we already gave up on (487 after our CANCEL): close its transaction
                self._send_ack(h, addr, self._late[cid][0].remote_target, branch=_via_branch(h.get("via", "")))
            return
        if 100 <= code < 200:
            early = self._parse_remote_rtp(body)
            if early:
                dlg.early_remote_rtp = early
                if self.rtp:
                    self.rtp.start_keepalive()  # open the RTP path early so the peer learns where our audio comes from
            log.info("[%s] outbound call progress: %s %s (callUuid=%s)", self.name, code, reason, dlg.call_uuid)
            return
        if code in (401, 407):
            # Non-2xx final responses are ACKed inside the INVITE transaction (same branch)
            self._send_ack(h, addr, dlg.remote_target, branch=_via_branch(h.get("via", "")), route_set=dlg.route_set)
            if dlg.answered:
                # A rejected session refresh is no reason to drop a call that is working
                log.warning("[%s] session refresh rejected (%s %s), refresh skipped (callUuid=%s)", self.name, code, reason, dlg.call_uuid)
                return
            challenge = h.get("proxy-authenticate") if code == 407 else h.get("www-authenticate")
            if dlg.auth_attempts >= 2 or not challenge:
                await self._fail_outbound(dlg, f"外呼 SIP 鉴权失败 ({code})：请核对分机号「{self.username}」与 SIP 认证密码")
                return
            dlg.auth_attempts += 1
            hdr = "Proxy-Authorization" if code == 407 else "Authorization"
            # The digest URI must be the Request-URI of the INVITE it authenticates
            self._send_invite(dlg, extra_headers={hdr: self._digest_auth(challenge, "INVITE", dlg.last_request_uri or dlg.remote_target)})
            return
        if 300 <= code < 400:
            self._send_ack(h, addr, dlg.remote_target, branch=_via_branch(h.get("via", "")), route_set=dlg.route_set)
            await self._fail_outbound(dlg, f"SIP 外呼被重定向 ({code} {reason})")
            return
        if 200 <= code < 300:
            contact = _split_headers(h.get("contact", ""))
            if contact:
                dlg.remote_target = _bare_uri(contact[0])
            dlg.to_header = h.get("to", dlg.to_header)
            record_route = _split_headers(h.get("record-route", ""))
            if record_route or not dlg.answered:
                dlg.route_set = record_route  # a refresh answer without Record-Route keeps the dialog's route set
            dlg.session_expires, dlg.session_refresher = _parse_session_expires(h.get("session-expires", ""))
            # ACK every 200 OK, including retransmissions of it (the peer keeps resending until ACKed)
            self._send_ack(h, addr, dlg.remote_target, route_set=dlg.route_set)
            if dlg.answered:
                # re-INVITE answer: follow the peer if it moved its media (hold / resume, media server switch)
                new_rtp = self._parse_remote_rtp(body)
                if new_rtp and new_rtp[0] != "0.0.0.0" and new_rtp != dlg.remote_rtp:
                    log.info("[%s] peer moved RTP to %s:%s (callUuid=%s)", self.name, new_rtp[0], new_rtp[1], dlg.call_uuid)
                    dlg.remote_rtp = new_rtp
                    dlg.rtp_peer_learned = False
                if body:
                    dlg.codec = self._negotiate_codec(body)
                self._schedule_session_refresh(dlg)
                return
            dlg.answered = True
            dlg.remote_rtp = self._parse_remote_rtp(body) or dlg.early_remote_rtp
            dlg.codec = self._negotiate_codec(body)
            log.info("[%s] outbound call answered: codec=%s rtp=%s (callUuid=%s)", self.name, dlg.codec, dlg.remote_rtp, dlg.call_uuid)
            if self.rtp:
                self.rtp.start_stream()
            self._schedule_session_refresh(dlg)
            # TTS and control-plane callbacks may take seconds: they must not stall SIP message handling
            self._spawn_bg(self._start_media(dlg))
            return
        if code >= 400:
            self._send_ack(h, addr, dlg.remote_target, branch=_via_branch(h.get("via", "")), route_set=dlg.route_set)
            if dlg.answered:
                log.warning("[%s] session refresh rejected: %s %s (callUuid=%s)", self.name, code, reason, dlg.call_uuid)
                return
            await self._fail_outbound(dlg, f"SIP 外呼失败 ({code} {reason})")

    async def _start_media(self, dlg: SipDialog) -> None:
        """Report the answered call and play the greeting once its synthesis has finished."""
        if self.rtp is not None:
            self.rtp.note_answered()
        if self.dialog is not dlg or dlg.ending:
            return
        rtp = self.rtp
        if dlg.sip_call_id:
            self.call_executor.bind_external_alias(dlg.call_uuid, dlg.sip_call_id)
        await self.call_executor.mark_media_connected(
            dlg.call_uuid,
            speak=rtp.send_pcm if rtp is not None else None,
            hangup=lambda reason, drain=False: self.request_hangup(dlg.call_uuid, reason, drain=drain),
            busy=rtp.is_busy if rtp is not None else None,
        )
        opening = b""
        give_up = time.monotonic() + OPENING_WAIT_SEC
        while self.dialog is dlg and not dlg.ending and time.monotonic() < give_up:
            opening = await self.call_executor.wait_opening_pcm(dlg.call_uuid, timeout=1.0)
            if opening or not self.call_executor.has_call(dlg.call_uuid):
                break
        if opening and self.rtp is not None and self.dialog is dlg and not dlg.ending:
            if self.media_transport != "hybrid" or dlg.call_uuid not in self.state.active_media_streams:
                self.rtp.send_pcm(opening)

    def _release_answered_orphan(self, h: dict[str, str], cid: str) -> None:
        """A 200 OK for a dialog we already tore down (the callee answered as we cancelled): ACK, then BYE."""
        contact = _split_headers(h.get("contact", ""))
        route_set = _split_headers(h.get("record-route", ""))
        target = _bare_uri(contact[0]) if contact else f"sip:{self.server_host}"
        self._send_ack(h, self.server, target, route_set=route_set)
        entry = self._late.pop(cid, None)
        if entry is None:
            return
        late_dlg = entry[0]
        late_dlg.to_header = h.get("to", late_dlg.to_header)
        late_dlg.remote_target = target
        late_dlg.route_set = route_set
        packet, send_addr, branch = self._in_dialog_request("BYE", late_dlg)
        self._send_request(packet, "BYE", branch, cid, send_addr, timeout=SIP_TX_TIMEOUT)
        log.info("[%s] callee answered after we gave up; ACK+BYE sent to release the call (callUuid=%s)", self.name, late_dlg.call_uuid)

    async def _on_invite_timeout(self, dlg: SipDialog | None) -> None:
        if dlg is None or self.dialog is not dlg or dlg.answered:
            return
        if dlg.provisional_seen:
            await self._fail_outbound(dlg, f"SIP 外呼无应答（{int(self.invite_timeout)} 秒内对端未接听）", cancel=True)
        else:
            await self._fail_outbound(dlg, f"SIP 服务器无应答（{int(SIP_TX_TIMEOUT)} 秒内 {self.server[0]}:{self.server[1]} 未回应呼叫请求）")

    async def _on_session_refresh_timeout(self, dlg: SipDialog | None) -> None:
        if dlg is not None:
            log.info("[%s] session refresh re-INVITE got no response (callUuid=%s)", self.name, dlg.call_uuid)

    # ---------- session refresh (RFC 4028) ----------

    def _schedule_session_refresh(self, dlg: SipDialog) -> None:
        # RFC 4028: without a refresher parameter the UAC (us) refreshes; "uas" means the peer takes care of it
        if dlg.session_refresher == "uas" or dlg.session_expires <= 0:
            return
        if self._session_task and not self._session_task.done():
            self._session_task.cancel()
        self._session_task = asyncio.create_task(self._session_refresh_loop(dlg, max(self.session_refresh_min, dlg.session_expires / 2.0)))

    async def _session_refresh_loop(self, dlg: SipDialog, delay: float) -> None:
        try:
            while not self._stopped:
                await asyncio.sleep(delay)
                if self.dialog is not dlg or dlg.ending or not self.transport:
                    return
                dlg.auth_attempts = 0
                self._send_invite(dlg, refresh=True)
                delay = max(self.session_refresh_min, dlg.session_expires / 2.0)
        except asyncio.CancelledError:
            pass

    # ---------- inbound calls ----------

    async def _handle_inbound_invite(self, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        sip_cid = h.get("call-id", "").strip() or secrets.token_hex(8)
        dlg = self.dialog
        if dlg is not None and dlg.sip_call_id == sip_cid:
            # re-INVITE (session refresh / hold / RTP move) or a retransmission of the answered INVITE
            new_rtp = self._parse_remote_rtp(body)
            if new_rtp and new_rtp[0] != "0.0.0.0":
                dlg.remote_rtp = new_rtp
                dlg.rtp_peer_learned = False  # the peer may have moved; allow symmetric re-learning
                dlg.codec = self._negotiate_codec(body)
            extra = {"Contact": self._contact(), "Content-Type": "application/sdp"}
            if h.get("session-expires"):
                extra["Session-Expires"] = h["session-expires"]
            self._respond(200, "OK", h, addr, body=self._sdp_answer(dlg.codec), extra=extra, to_tag=dlg.to_tag or None)
            return
        if dlg is not None and not dlg.ending:
            self._respond(486, "Busy Here", h, addr)
            return
        if sip_cid in self._inbound_pending:
            # Retransmission while a session is still being matched: the caller already holds our 100 Trying
            self._respond(100, "Trying", h, addr, to_tag=self._inbound_pending[sip_cid]["to_tag"])
            return
        to_tag = self._tag()
        pending = {"h": h, "addr": addr, "to_tag": to_tag, "cancelled": False}
        self._inbound_pending[sip_cid] = pending
        self._respond(100, "Trying", h, addr, to_tag=to_tag)
        # Matching the caller with a session is an HTTP round trip: keep it off the SIP receive path so a CANCEL
        # (or anything else) that arrives meanwhile is handled at once
        self._spawn_bg(self._answer_inbound(sip_cid, pending, body))

    async def _answer_inbound(self, sip_cid: str, pending: dict[str, Any], body: str) -> None:
        h, addr, to_tag = pending["h"], pending["addr"], pending["to_tag"]
        caller = self._uri_user(h.get("from", ""))
        remote_rtp = self._parse_remote_rtp(body)
        codec = self._negotiate_codec(body)
        call_uuid = ""
        if self.inbound_resolver is not None:
            with contextlib.suppress(Exception):
                call_uuid = await self.inbound_resolver(sip_cid, self.ws_ext or self.username, caller)
        if self._inbound_pending.get(sip_cid) is pending:
            self._inbound_pending.pop(sip_cid, None)
        if call_uuid and pending["cancelled"]:
            # The caller gave up while we were matching: release the session and close the INVITE properly
            await self._notify_control_plane(call_uuid, "对端取消呼叫", timeout=8.0)
            self._respond(487, "Request Terminated", h, addr, to_tag=to_tag)
            return
        if not call_uuid:
            self._respond(480, "Temporarily Unavailable", h, addr, to_tag=to_tag)
            return
        current = self.dialog
        if current is not None and not current.ending:
            # Another call was answered on this line in the meantime
            self._respond(486, "Busy Here", h, addr, to_tag=to_tag)
            await self._notify_control_plane(call_uuid, "线路忙，未接入呼入", timeout=8.0)
            return
        to_header = h.get("to", "")
        if "tag=" not in to_header:
            to_header = f"{to_header};tag={to_tag}"
        self.dialog = SipDialog(
            call_uuid=call_uuid,
            sip_call_id=sip_cid,
            direction="inbound",
            addr=addr,
            from_header=h.get("from", ""),
            to_header=to_header,
            cseq=self.cseq,
            remote_rtp=remote_rtp,
            codec=codec,
            to_tag=to_tag,
            remote_target=_bare_uri((_split_headers(h.get("contact", "")) or [f"sip:{caller}@{addr[0]}"])[0]),
            invite_headers=dict(h),
            invite_addr=addr,
        )
        if self.rtp:
            self.rtp.reset_for_call()
        self.call_executor.bind_external_alias(call_uuid, sip_cid)
        self._respond(180, "Ringing", h, addr, to_tag=to_tag)
        self._respond(200, "OK", h, addr, body=self._sdp_answer(codec), extra={"Contact": self._contact(), "Content-Type": "application/sdp"}, to_tag=to_tag)
        self.dialog.answered = True
        if self.rtp:
            self.rtp.start_stream()
        log.info("[%s] inbound call from %s answered (callUuid=%s)", self.name, caller, call_uuid)
        self._spawn_bg(self._start_media(self.dialog))

    # ---------- request builders ----------

    def _route_target(self, dlg: SipDialog) -> tuple[str, dict[str, str], tuple[str, int]]:
        """(Request-URI, extra headers, send address) for a request inside the dialog, honouring its Route set.

        Loose routes (";lr"): the Request-URI stays the remote target and the whole Route set travels in Route headers.
        Strict routes: the first Route becomes the Request-URI and the remote target moves to the end of the Route set.
        """
        remote = _bare_uri(dlg.remote_target)
        if not dlg.route_set:
            return remote or f"sip:{self.server_host}", {}, dlg.addr
        first = dlg.route_set[0]
        route_host, route_port = _uri_target(first)
        send_addr = (route_host or dlg.addr[0], route_port or dlg.addr[1])
        if _is_loose_route(first):
            return remote or f"sip:{self.server_host}", {"Route": ", ".join(dlg.route_set)}, send_addr
        rest = dlg.route_set[1:] + ([remote] if remote else [])
        route_headers = {"Route": ", ".join(u if u.strip().startswith("<") else f"<{u}>" for u in rest)} if rest else {}
        return _bare_uri(first), route_headers, send_addr

    def _in_dialog_request(
        self,
        method: str,
        dlg: SipDialog,
        *,
        body: str = "",
        content_type: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> tuple[bytes, tuple[str, int], str]:
        """Build a request inside a dialog (being established or established).

        Returns (packet, send_addr, branch).
        """
        if dlg.direction == "inbound":
            from_hdr, to_hdr = dlg.to_header, dlg.from_header
        else:
            from_hdr, to_hdr = dlg.from_header, dlg.to_header
        branch = self._branch()
        request_uri, route_headers, send_addr = self._route_target(dlg)
        dlg.last_request_uri = request_uri  # a challenged retry must sign exactly this URI
        headers: dict[str, str] = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={branch};rport",
            "Max-Forwards": "70",
            "From": from_hdr,
            "To": to_hdr,
            "Call-ID": dlg.sip_call_id,
            "CSeq": f"{self.cseq} {method}",
            **route_headers,
            "Contact": self._contact(),
            "Allow": SIP_ALLOW_METHODS,
            "User-Agent": self._user_agent(),
        }
        if content_type:
            headers["Content-Type"] = content_type
        if extra_headers:
            headers.update(extra_headers)
        dlg.cseq = self.cseq
        self.cseq += 1
        return self._build_request(method, request_uri, headers, body), send_addr, branch

    def _build_cancel_packet(self, dlg: SipDialog) -> bytes:
        # CANCEL belongs to the INVITE transaction: same branch, same CSeq number, same Request-URI
        headers = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={dlg.invite_branch};rport",
            "Max-Forwards": "70",
            "From": dlg.from_header,
            "To": dlg.to_header,
            "Call-ID": dlg.sip_call_id,
            "CSeq": f"{dlg.invite_cseq} CANCEL",
            "User-Agent": self._user_agent(),
        }
        return self._build_request("CANCEL", dlg.remote_target, headers)

    def _send_ack(
        self,
        h: dict[str, str],
        addr: tuple[str, int],
        target_uri: str,
        *,
        branch: str | None = None,
        route_set: list[str] | None = None,
    ) -> None:
        """ACK a response: a 2xx ACK is its own transaction (new branch); a non-2xx ACK reuses the INVITE branch."""
        if not self.transport:
            return
        # An ACK follows the same routing rules as any other request of the dialog
        view = SipDialog(
            call_uuid="", sip_call_id="", direction="outbound", addr=addr, from_header="", to_header="", cseq=0,
            remote_target=target_uri or "", route_set=list(route_set or []),
        )
        request_uri, route_headers, send_addr = self._route_target(view)
        cseq_num = h.get("cseq", "1").split()[0] or "1"
        headers = {
            "Via": f"SIP/2.0/UDP {self.advertise_host}:{self.local_port};branch={branch or self._branch()};rport",
            "Max-Forwards": "70",
            "From": h.get("from", ""),
            "To": h.get("to", ""),
            "Call-ID": h.get("call-id", ""),
            "CSeq": f"{cseq_num} ACK",
            **route_headers,
            "User-Agent": self._user_agent(),
        }
        with contextlib.suppress(OSError):
            self.transport.sendto(self._build_request("ACK", request_uri, headers), send_addr)

    # ---------- lifecycle & status ----------

    async def stop(self) -> None:
        if self._stopped:
            return
        dlg = self.dialog
        final_sends = False
        if dlg is not None:
            if self.transport:
                # Release the far end before the socket goes away
                if not dlg.answered and dlg.direction == "outbound":
                    packet, send_addr = self._build_cancel_packet(dlg), dlg.addr
                else:
                    packet, send_addr, _branch = self._in_dialog_request("BYE", dlg)
                with contextlib.suppress(OSError):
                    self.transport.sendto(packet, send_addr)
                final_sends = True
            self._teardown_dialog(dlg)
            self._remember_late(dlg)
            # The line goes away under a live call (reconfigure / shutdown): the control plane must learn the call ended
            await self._notify_control_plane(dlg.call_uuid, "线路配置变更或语音执行面重启，通话已结束", timeout=8.0)
        self._stopped = True
        if self.transport and self.local_port:
            # Best-effort unregister (Expires: 0) so the server stops routing calls to this line
            auth = self._digest_auth(self.register_challenge, "REGISTER", self._register_uri()) if self.register_challenge else None
            packet, _branch = self._build_register_packet(authorization=auth, expires=0)
            with contextlib.suppress(OSError):
                self.transport.sendto(packet, self.server)
            final_sends = True
        if final_sends:
            # UDP sends complete asynchronously (Windows Proactor): closing the socket right away would drop them
            await asyncio.sleep(STOP_FLUSH_DELAY)
        tasks = (self._refresh_task, self._timeout_task, self._session_task, self._tx_task, self._rx_task)
        for task in tasks:
            if task and not task.done():
                task.cancel()
        self._refresh_task = self._timeout_task = self._session_task = self._tx_task = self._rx_task = None
        await self._close_transport()
        if self.rtp is not None:
            rtp, self.rtp = self.rtp, None
            await rtp.stop()
        self.registered = False

    def status_dict(self) -> dict[str, Any]:
        return {
            "registered": self.registered,
            "sipStatus": self.sip_status,
            "sipError": self.sip_error,
            "registeredAt": self.registered_at,
            "localAddr": f"{self.advertise_host}:{self.local_port}" if self.local_port else "",
            "publicAddr": self.public_addr,
            "contact": self._contact() if self.local_port else "",
            "rxDropped": self._rx_dropped,
            "server": f"{self.server[0]}:{self.server[1]}",
            "username": self.username,
            "codec": self.codec,
            "rtpPort": self.rtp_port,
            "activeCall": self.dialog.call_uuid if self.dialog is not None else "",
            "rtpStats": dict(self.rtp.stats) if self.rtp is not None else {},
        }

    # ---------- SDP ----------

    @staticmethod
    def _uri_user(uri: str) -> str:
        m = re.search(r"sip:([^@>;:\s]+)@", uri or "")
        return m.group(1) if m else ""

    @staticmethod
    def _parse_remote_rtp(body: str) -> tuple[str, int] | None:
        m = re.search(r"c=IN IP4 (\S+)", body or "")
        if not m:
            return None
        m_port = re.search(r"m=audio (\d+)", body or "")
        if not m_port:
            return None
        return m.group(1), int(m_port.group(1))

    def _negotiate_codec(self, body: str) -> str:
        """Codec from the peer's SDP: its first G.711 payload type wins; keep the configured one otherwise."""
        m = re.search(r"m=audio \d+ RTP/AVP ([0-9 ]+)", body or "")
        for pt in ((m.group(1) or "").split() if m else []):
            if pt == "0":
                return "pcmu"
            if pt == "8":
                return "pcma"
        return self.codec

    def _sdp(self, codecs: list[str]) -> str:
        pts = [SIP_CODEC_PT[c] for c in codecs] + [101]
        rtpmaps = [f"a=rtpmap:{SIP_CODEC_PT[c]} {SIP_CODEC_NAME[c]}/8000" for c in codecs]
        return (
            "v=0\r\n"
            f"o=- {self._sdp_session} {self._sdp_version} IN IP4 {self.advertise_host}\r\n"
            "s=AICall\r\n"
            f"c=IN IP4 {self.advertise_host}\r\n"
            "t=0 0\r\n"
            f"m=audio {self.rtp_port} RTP/AVP {' '.join(str(pt) for pt in pts)}\r\n"
            + "\r\n".join(rtpmaps)
            + "\r\na=rtpmap:101 telephone-event/8000\r\n"
            "a=fmtp:101 0-16\r\n"
            "a=sendrecv\r\n"
            "a=ptime:20\r\n"
        )

    def _sdp_answer(self, codec: str) -> str:
        """Answer to an inbound offer: exactly the negotiated codec."""
        return self._sdp([codec])

    def _sdp_offer(self) -> str:
        """Outbound offer lists both G.711 variants (configured one first) so any carrier can answer."""
        self._sdp_version += 1
        return self._sdp([self.codec, "pcma" if self.codec == "pcmu" else "pcmu"])


# ==================== 5. Line Manager ====================

class SipLineManager:
    """Owns one SipLineAgent per SIP-capable line and exposes the call-level API used by the runtime endpoints."""

    def __init__(
        self,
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
    def sip_cfg(state: Any) -> dict[str, Any]:
        cfg = (getattr(state, "configs", None) or {}).get("sip") or {}
        return cfg if isinstance(cfg, dict) else {}

    @staticmethod
    def _needs_sip_ua(line: dict[str, Any], sip_cfg: dict[str, Any] | None = None) -> bool:
        if not line.get("enabled"):
            return False
        host, _port = SipLineAgent.resolve_endpoint(line, sip_cfg)
        transport = str(line.get("mediaTransport") or "rtp").strip().lower()
        return bool(host and str(line.get("username") or "").strip() and transport in ("rtp", "hybrid"))

    def _build_agent(self, cfg: dict[str, Any]) -> SipLineAgent:
        return SipLineAgent(
            cfg,
            state=self._state,
            call_executor=self._call_executor,
            inbound_resolver=self._inbound_resolver,
            http_client_getter=self._http_client_getter,
        )

    async def reconcile(self, lines: list[dict[str, Any]] | None) -> None:
        """Bring the agent set in line with the desired line list; restart agents whose relevant config changed."""
        async with self._lock:
            sip_cfg = self.sip_cfg(self._state)
            desired: dict[int, dict[str, Any]] = {}
            for line in lines or []:
                lid = int(line.get("id") or 0)
                if lid > 0 and self._needs_sip_ua(line, sip_cfg):
                    desired[lid] = line
            for lid in list(self._agents):
                if lid not in desired:
                    agent = self._agents.pop(lid)
                    with contextlib.suppress(Exception):
                        await agent.stop()
                    log.info("[%s] SIP agent stopped (line disabled, removed or no longer SIP)", agent.name)
            for lid, cfg in desired.items():
                existing = self._agents.get(lid)
                if existing is not None and not existing._stopped and existing.config_signature() == SipLineAgent.signature_of(cfg, sip_cfg):
                    existing.name = str(cfg.get("name") or existing.name)
                    continue
                if existing is not None:
                    self._agents.pop(lid, None)
                    with contextlib.suppress(Exception):
                        await existing.stop()
                agent = self._build_agent(cfg)
                self._agents[lid] = agent
                await agent.start()

    async def restart_line(self, line_id: int) -> dict[str, Any]:
        async with self._lock:
            sip_cfg = self.sip_cfg(self._state)
            cfg = next((l for l in (getattr(self._state, "lines", None) or []) if int(l.get("id") or 0) == int(line_id)), None)
            existing = self._agents.pop(int(line_id), None)
            if existing is not None:
                with contextlib.suppress(Exception):
                    await existing.stop()
            if cfg is None or not self._needs_sip_ua(cfg, sip_cfg):
                return {"lineId": int(line_id), "sipStatus": "disabled"}
            agent = self._build_agent(cfg)
            self._agents[int(line_id)] = agent
            await agent.start()
            return {"lineId": int(line_id), **agent.status_dict()}

    def _agent_for_call(self, call_uuid: str) -> SipLineAgent | None:
        for agent in self._agents.values():
            dlg = agent.dialog
            if dlg is not None and dlg.call_uuid == call_uuid:
                return agent
        return None

    async def dial_outbound(self, line_id: int, phone: str, call_uuid: str) -> str:
        agent = self._agents.get(int(line_id or 0))
        if agent is None:
            raise RuntimeError("SIP 线路未就绪（线路未启用 SIP 或语音执行面尚未加载该线路）")
        return await agent.dial_outbound(phone, call_uuid)

    async def hangup_call(self, call_uuid: str) -> bool:
        agent = self._agent_for_call(call_uuid)
        return await agent.hangup(call_uuid) if agent is not None else False

    def send_agent_audio(self, call_uuid: str, pcm16: bytes) -> bool:
        agent = self._agent_for_call(call_uuid)
        if agent is None or agent.rtp is None:
            return False
        # A human agent's voice must reach the line even while the AI itself is muted (handover)
        agent.rtp.send_pcm(pcm16, force=True)
        return True

    def mute_call(self, call_uuid: str) -> bool:
        agent = self._agent_for_call(call_uuid)
        if agent is None or agent.rtp is None:
            return False
        agent.rtp.mute()
        return True

    def resume_call(self, call_uuid: str) -> bool:
        agent = self._agent_for_call(call_uuid)
        if agent is None or agent.rtp is None or agent.dialog is None:
            return False
        agent.rtp.unmute()
        agent.rtp.start_stream()
        return True

    def status_snapshot(self) -> dict[str, Any]:
        return {str(lid): agent.status_dict() for lid, agent in self._agents.items()}

    async def stop_all(self) -> None:
        async with self._lock:
            agents, self._agents = list(self._agents.values()), {}
            for agent in agents:
                with contextlib.suppress(Exception):
                    await agent.stop()
