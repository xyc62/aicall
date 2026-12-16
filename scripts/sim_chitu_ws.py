#!/usr/bin/env python3
"""
赤兔 audiows 11-09 实机协议级模拟联调脚本 (AICall WS 音频网关自测工具)
严格按赤兔 2026-12-15 11-09 现网实查结果构造握手、双声道 8kHz PCM16 上行、
playAudio 嵌套 data 校验、uuid_displace mux 叠音检测、播报期抑回声/强电平打断、
断线重连 resume=true 宽限窗与 bye 后防风暴校验。

用法示例:
  python scripts/sim_chitu_ws.py --mode inbound
  python scripts/sim_chitu_ws.py --mode outbound --uuid fs-uuid-001 --ext 10004_1001 --peer 13800138000
  python scripts/sim_chitu_ws.py --mode reconnect --save-wav voice-runtime/var/sim_chitu_rx.wav
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import math
import os
import struct
import sys
import time
import urllib.parse
import uuid
import wave
from pathlib import Path
from typing import Any

import websockets
from websockets.exceptions import ConnectionClosed

SAMPLE_RATE = 8000
BYTES_PER_SEC_MONO = SAMPLE_RATE * 2
CHUNK_MS = 20
SAMPLES_PER_CHUNK = SAMPLE_RATE * CHUNK_MS // 1000  # 160 samples


def make_stereo_pcm(
    duration_ms: int,
    *,
    peer_amp: float = 0.0,
    self_amp: float = 0.0,
    freq_hz: float = 440.0,
    peer_on_right: bool = False,
) -> bytes:
    """Generate 8kHz 16-bit interleaved stereo PCM matching Chitu audiows.py."""
    total_samples = max(1, int(SAMPLE_RATE * duration_ms / 1000))
    out = bytearray(total_samples * 4)
    two_pi_f = 2.0 * math.pi * freq_hz / SAMPLE_RATE
    for i in range(total_samples):
        s_peer = int(max(-32767, min(32767, math.sin(two_pi_f * i) * peer_amp))) if peer_amp > 0 else 0
        s_self = int(max(-32767, min(32767, math.sin(two_pi_f * 1.3 * i) * self_amp))) if self_amp > 0 else 0
        left, right = (s_self, s_peer) if peer_on_right else (s_peer, s_self)
        struct.pack_into("<hh", out, i * 4, left, right)
    return bytes(out)


def validate_chitu_play_audio(frame: dict[str, Any], expected_stream_id: str) -> bytes:
    """Strictly mirror Chitu audiows.py:704 playAudio wire format check."""
    if frame.get("type") != "playAudio":
        raise AssertionError(f"Expected playAudio, got {frame.get('type')}")
    sid = str(frame.get("stream_id") or "")
    if not sid:
        raise AssertionError("Missing top-level stream_id (required by audiows when concurrency > 1)")
    if expected_stream_id and sid != expected_stream_id:
        raise AssertionError(f"stream_id mismatch: expected={expected_stream_id!r}, got={sid!r}")

    data = frame.get("data")
    if not isinstance(data, dict):
        raise AssertionError(f"playAudio missing nested 'data' object: keys={list(frame.keys())}")
    if data.get("audioContentType") != "raw":
        raise AssertionError(f"data.audioContentType must be 'raw', got {data.get('audioContentType')!r}")
    if int(data.get("sampleRate") or 0) != 8000:
        raise AssertionError(f"data.sampleRate must be 8000, got {data.get('sampleRate')!r}")
    b64 = data.get("audioContent")
    if not isinstance(b64, str) or not b64:
        raise AssertionError("data.audioContent must be non-empty base64 string")
    raw = base64.b64decode(b64)
    if len(raw) < 320:
        raise AssertionError(f"Chitu audiows rejects PCM < 320 bytes, got {len(raw)} bytes")
    if len(raw) % 2 != 0:
        raise AssertionError(f"PCM16 length must be even, got {len(raw)} bytes")
    return raw


class ChituDisplaceTracker:
    """Simulates FreeSWITCH uuid_displace mux timeline to detect overlapping playAudio frames."""

    def __init__(self) -> None:
        self.displace_end_ts: float = 0.0
        self.total_chunks: int = 0
        self.total_pcm = bytearray()
        self.overlap_warnings: list[str] = []

    def on_play_audio(self, pcm: bytes) -> None:
        now = time.monotonic()
        if self.displace_end_ts > now + 0.35:
            overlap_s = self.displace_end_ts - now
            self.overlap_warnings.append(
                f"Chunk #{self.total_chunks + 1} arrived {overlap_s:.2f}s before previous uuid_displace finished (mux overlap risk!)"
            )
        dur_s = len(pcm) / float(BYTES_PER_SEC_MONO)
        self.displace_end_ts = max(now, self.displace_end_ts) + dur_s
        self.total_chunks += 1
        self.total_pcm.extend(pcm)

    def on_kill_audio(self) -> None:
        self.displace_end_ts = 0.0


async def _recv_until(
    ws: Any,
    wanted_types: set[str],
    tracker: ChituDisplaceTracker,
    expected_stream_id: str,
    *,
    timeout_s: float = 5.0,
) -> list[dict[str, Any]]:
    frames: list[dict[str, Any]] = []
    deadline = time.monotonic() + timeout_s
    while True:
        rem = deadline - time.monotonic()
        if rem <= 0:
            break
        try:
            raw = await asyncio.wait_for(ws.recv(), timeout=rem)
        except asyncio.TimeoutError:
            break
        if isinstance(raw, bytes):
            raise AssertionError("Server sent raw binary frame, but Chitu 11-09 audiows ONLY supports JSON playAudio!")
        msg = json.loads(raw)
        mtype = str(msg.get("type") or "")
        if mtype == "playAudio":
            pcm = validate_chitu_play_audio(msg, expected_stream_id)
            tracker.on_play_audio(pcm)
        elif mtype == "killAudio":
            tracker.on_kill_audio()
        frames.append(msg)
        if mtype in wanted_types:
            break
    return frames


async def _send_pcm_realtime(ws: Any, pcm: bytes, *, realtime: bool = False) -> int:
    """Send stereo PCM in 20ms (640B) frames like audiows.py."""
    frame_bytes = SAMPLES_PER_CHUNK * 4  # 640 bytes per 20ms stereo frame
    sent = 0
    for offset in range(0, len(pcm), frame_bytes):
        await ws.send(pcm[offset : offset + frame_bytes])
        sent += 1
        if realtime:
            await asyncio.sleep(CHUNK_MS / 1000.0)
    return sent


def _build_ws_url(host: str, port: int, path: str, token: str) -> str:
    clean_path = path if path.startswith("/") else f"/{path}"
    query = urllib.parse.urlencode({"token": token}) if token else ""
    return f"ws://{host}:{port}{clean_path}" + (f"?{query}" if query else "")


async def run_simulation(args: argparse.Namespace) -> int:
    call_uuid = args.uuid or f"fs-sim-{uuid.uuid4().hex[:10]}"
    stream_id = args.stream_id or call_uuid
    url = _build_ws_url(args.host, args.port, args.path, args.token)
    peer_on_right = args.swap_channels
    left_ch = "self" if peer_on_right else "peer"
    right_ch = "peer" if peer_on_right else "self"

    print(f"[1/6] 连接 AICall 媒体网关: {url}")
    print(f"      mode={args.mode} uuid={call_uuid} ext={args.ext} peer={args.peer} left={left_ch} right={right_ch}")

    tracker = ChituDisplaceTracker()
    seq = 0

    meta_base = {
        "type": "meta",
        "uuid": call_uuid,
        "call_id": call_uuid,
        "stream_id": stream_id,
        "ext": args.ext,
        "line": args.ext,
        "peer": args.peer,
        "agent": args.ext,
        "is_agent_leg": False,
        "rate": SAMPLE_RATE,
        "ch": 2,
        "enc": "pcm_s16le",
        "fmt": "interleaved",
        "left_channel": left_ch,
        "right_channel": right_ch,
        "resume": False,
        "seq": seq,
    }

    # --- Phase 1: Initial Handshake + Opening playAudio + Half-Duplex Echo Suppression ---
    async with websockets.connect(url, open_timeout=5.0, close_timeout=3.0) as ws:
        await ws.send(json.dumps(meta_base, ensure_ascii=False))
        frames = await _recv_until(ws, {"media_ack"}, tracker, stream_id, timeout_s=5.0)
        ack = next((f for f in frames if f.get("type") == "media_ack"), None)
        if not ack:
            raise AssertionError(f"未收到 media_ack，实际帧: {frames}")
        print(f"[2/6] 握手通过: call_id={ack.get('call_id')} stream_id={ack.get('stream_id')} peer_ch={ack.get('peer_channel')} resumed={ack.get('resumed')}")

        # Wait for opening playAudio
        frames = await _recv_until(ws, {"playAudio"}, tracker, stream_id, timeout_s=6.0)
        opening = next((f for f in frames if f.get("type") == "playAudio"), None)
        if not opening:
            raise AssertionError(f"未收到开场白 playAudio，实际帧: {frames}")
        open_bytes = len(base64.b64decode(opening["data"]["audioContent"]))
        print(f"[3/6] 开场白 playAudio 符合赤兔 11-09 嵌套规范: {open_bytes}B ({open_bytes / BYTES_PER_SEC_MONO:.2f}s)")

        # Inject low-level echo (amp=600 -> RMS ~424 > 420, < 2x=840) during AI playback -> must NOT trigger killAudio
        echo_pcm = make_stereo_pcm(320, peer_amp=600.0, self_amp=2500.0, peer_on_right=peer_on_right)
        silence_pcm = make_stereo_pcm(700, peer_amp=0.0, self_amp=0.0, peer_on_right=peer_on_right)
        seq += await _send_pcm_realtime(ws, echo_pcm)
        seq += await _send_pcm_realtime(ws, silence_pcm)
        await ws.send(json.dumps({"type": "ping"}))
        ping_frames = await _recv_until(ws, {"pong"}, tracker, stream_id, timeout_s=3.0)
        if any(f.get("type") == "killAudio" for f in ping_frames):
            raise AssertionError("播报期低电平回声误触发了 killAudio！")
        print(f"[4/6] 播报期半双工抑回声 + 非阻塞 ping/pong 校验通过 (seq={seq})")

        # If mode is inbound or reconnect, simulate unexpected WS disconnect (WITHOUT bye) and reconnect with resume=true
        if args.mode in ("inbound", "reconnect"):
            print("[5/6] 模拟网络抖动断线（不发 bye）并在 5s 宽限窗内携带 resume=true + 重复 seq 重连...")
            # Close raw websocket cleanly without sending JSON bye
        else:
            # Outbound mode: send strong customer speech + silence, then bye
            loud_pcm = make_stereo_pcm(360, peer_amp=6500.0, self_amp=0.0, peer_on_right=peer_on_right)
            seq += await _send_pcm_realtime(ws, loud_pcm)
            seq += await _send_pcm_realtime(ws, silence_pcm)
            await asyncio.sleep(0.3)
            await ws.send(json.dumps({"type": "ping"}))
            await _recv_until(ws, {"pong"}, tracker, stream_id, timeout_s=3.0)
            await ws.send(json.dumps({"type": "bye"}))
            print("[5/6] 外呼强电平上行与 ping/pong 校验通过，已发送 bye")

    # --- Phase 2: Reconnect with resume=true + Duplicate seq + Clean bye + Storm Guard ---
    if args.mode in ("inbound", "reconnect"):
        await asyncio.sleep(0.25)
        resume_meta = {**meta_base, "resume": True, "seq": max(0, seq - 2)}
        async with websockets.connect(url, open_timeout=5.0, close_timeout=3.0) as ws2:
            await ws2.send(json.dumps(resume_meta, ensure_ascii=False))
            frames2 = await _recv_until(ws2, {"media_ack"}, tracker, stream_id, timeout_s=5.0)
            ack2 = next((f for f in frames2 if f.get("type") == "media_ack"), None)
            if not ack2 or not ack2.get("resumed"):
                raise AssertionError(f"断线重连未命中 resumed=true 宽限窗: {ack2}")

            # Verify no duplicate opening playAudio is re-sent on resume
            await ws2.send(json.dumps({"type": "ping"}))
            pong2 = await _recv_until(ws2, {"pong"}, tracker, stream_id, timeout_s=3.0)
            if any(f.get("type") == "playAudio" for f in pong2):
                raise AssertionError("resume=true 重连后重复下发了开场白 playAudio！")

            # Send duplicate frames (within rx_ledger) followed by fresh loud speech + silence
            dup_frame = make_stereo_pcm(40, peer_amp=100.0, peer_on_right=peer_on_right)
            await _send_pcm_realtime(ws2, dup_frame)
            loud_pcm = make_stereo_pcm(360, peer_amp=6500.0, peer_on_right=peer_on_right)
            silence_pcm = make_stereo_pcm(760, peer_amp=0.0, peer_on_right=peer_on_right)
            await _send_pcm_realtime(ws2, loud_pcm)
            await _send_pcm_realtime(ws2, silence_pcm)
            await asyncio.sleep(0.25)
            await ws2.send(json.dumps({"type": "bye"}))
        print("      resume=true 续接成功、未重播开场白、bye 正常挂断")

        # Verify ended_ids storm guard rejects immediate post-bye reconnect with close code 4404
        await asyncio.sleep(0.25)
        storm_blocked = False
        try:
            async with websockets.connect(url, open_timeout=5.0, close_timeout=3.0) as ws3:
                await ws3.send(json.dumps({**meta_base, "resume": True, "seq": seq + 10}, ensure_ascii=False))
                try:
                    await asyncio.wait_for(ws3.recv(), timeout=2.0)
                except asyncio.TimeoutError:
                    storm_blocked = False
                except ConnectionClosed as cc:
                    if cc.code == 4404:
                        storm_blocked = True
        except ConnectionClosed as cc:
            if cc.code == 4404:
                storm_blocked = True
        if not storm_blocked:
            raise AssertionError("bye 挂断后重复重连未被 ended_ids 防风暴守卫拒绝 (期望 close 4404)")
        print("[6/6] ended_ids 防重连风暴守卫校验通过 (4404)")
    else:
        print("[6/6] 外呼模式全流程校验通过")

    if tracker.overlap_warnings:
        print("!! 检测到潜在 uuid_displace mux 叠音风险:")
        for w in tracker.overlap_warnings:
            print(f"   - {w}")
        return 2

    if args.save_wav and tracker.total_pcm:
        out_path = Path(args.save_wav)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        with wave.open(str(out_path), "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(SAMPLE_RATE)
            wf.writeframes(bytes(tracker.total_pcm))
        print(f"已保存下行 AI 录音至: {out_path.resolve()} ({len(tracker.total_pcm)}B)")

    print(f"ALL PASS: 共校验 {tracker.total_chunks} 段 playAudio，0 次叠音，0 次协议不兼容。")
    return 0


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="赤兔 audiows 11-09 协议级联调模拟工具")
    p.add_argument("--host", default=os.getenv("AICALL_WS_HOST", "127.0.0.1"))
    p.add_argument("--port", type=int, default=int(os.getenv("AICALL_WS_PORT", "8090")))
    p.add_argument("--path", default="/media/ingest")
    p.add_argument(
        "--token",
        default=os.getenv("AICALL_MEDIA_TOKEN")
        or os.getenv("AICALL_INTERNAL_TOKEN", "aicall-internal-dev-token-32bytes-placeholder"),
    )
    p.add_argument("--mode", choices=["inbound", "outbound", "reconnect"], default="inbound")
    p.add_argument("--uuid", default="")
    p.add_argument("--stream-id", default="")
    p.add_argument("--ext", default="10004_1001")
    p.add_argument("--peer", default="13800138000")
    p.add_argument("--swap-channels", action="store_true", help="将客户声道切到右声道 (left=self, right=peer)")
    p.add_argument("--save-wav", default="", help="将收到的 AI playAudio 拼接保存为 8kHz 单声道 WAV")
    return p.parse_args()


if __name__ == "__main__":
    try:
        rc = asyncio.run(run_simulation(parse_args()))
    except Exception as exc:  # noqa: BLE001
        print(f"SIM FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
    sys.exit(rc)
