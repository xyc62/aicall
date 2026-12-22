"""SIP user-agent tests against a loopback fake SIP proxy: registration, outbound calls, media, teardown."""
from __future__ import annotations

import asyncio
import hashlib
import logging
import struct
import sys
import time
from pathlib import Path
from types import SimpleNamespace

import numpy as np
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import app.call_executor as call_executor_module
import app.sip_ua as sip_ua
from app.call_executor import LiveCallExecutor
from app.dialogue_engine import DialogueEngine
from app.media_engines import pcm16_rms
from app.sip_ua import SipLineAgent, SipLineManager, SipRtpProtocol, digest_authorization, parse_rtp
from app.state import RuntimeState
from fake_sip_server import NONCE, FakeSipServer, PacketSink, auth_params, build_request, digest_response
from test_anti_jump_engine import _sample_compiled_graph


async def wait_until(pred, timeout: float = 5.0, interval: float = 0.02, what: str = "condition"):
    deadline = time.monotonic() + timeout
    while True:
        value = pred()
        if value:
            return value
        if time.monotonic() > deadline:
            raise AssertionError(f"timed out waiting for {what}")
        await asyncio.sleep(interval)


async def wait_playback_idle(agent: SipLineAgent, timeout: float = 8.0) -> None:
    """Wait until the agent's RTP queue drained and the last speech frame is 800 ms old (opening finished)."""
    stable_since = time.monotonic()
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        rtp = agent.rtp
        assert rtp is not None
        # Outbound silence frames never stop, so "idle" is judged on speech frames alone: queue empty and no
        # speech frame sent for 600 ms (past the 500 ms echo tail, after which customer audio is no longer gated)
        idle = not rtp._pending_frames and (rtp._speech_sent_at == 0.0 or time.monotonic() - rtp._speech_sent_at >= 0.6)
        if not idle:
            stable_since = time.monotonic()
        elif time.monotonic() - stable_since > 0.2:
            return
        await asyncio.sleep(0.05)
    raise AssertionError("opening playback did not finish")


class Harness:
    def __init__(self, monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
        monkeypatch.setenv("AICALL_SIP_PORT_START", "25800")
        monkeypatch.setenv("AICALL_SIP_ADVERTISE_HOST", "127.0.0.1")
        # Keep test recordings out of the shared voice-runtime/var/recordings folder
        real_recorder = call_executor_module.CallAudioRecorder
        recordings_dir = tmp_path / "recordings"
        monkeypatch.setattr(call_executor_module, "CallAudioRecorder", lambda call_uuid: real_recorder(call_uuid, recordings_dir=recordings_dir))
        self.state = RuntimeState()
        self.state.configs["sip"] = {"rtpPortStart": 26400, "rtpPortEnd": 26600}
        # Real media refuses to start without a speech engine; the tests only need audible frames
        self.state.configs["tts"] = {"allowPlaceholderAudio": True}
        self.events: list[dict] = []
        self.asr_inputs: list[bytes] = []
        self.asr_text = "你们学费多少钱"  # what the fake recogniser answers for audible speech
        self.asr_gate: asyncio.Event | None = None  # when set, every ASR call blocks on it (slow recogniser)
        self.agents: list[SipLineAgent] = []
        self.servers: list[FakeSipServer] = []
        self.bg: set[asyncio.Task] = set()
        self._line_seq = 0
        self._call_seq = 0
        self.executor = LiveCallExecutor(self.state, DialogueEngine(), self._notify)
        monkeypatch.setattr(sip_ua, "transcribe_pcm16", self._fake_transcribe)

    async def _notify(self, evt: dict) -> None:
        self.events.append(dict(evt))

    async def _fake_transcribe(self, pcm_bytes: bytes, asr_cfg: dict, http_client=None) -> str:
        self.asr_inputs.append(bytes(pcm_bytes))
        if self.asr_gate is not None:
            await self.asr_gate.wait()
        return self.asr_text if pcm16_rms(pcm_bytes) > 100 else ""

    def spawn(self, coro) -> asyncio.Task:
        task = asyncio.create_task(coro)
        self.bg.add(task)
        task.add_done_callback(self.bg.discard)
        return task

    async def server(self, **kw) -> FakeSipServer:
        srv = FakeSipServer(**kw)
        await srv.start()
        self.servers.append(srv)
        return srv

    async def agent(self, srv: FakeSipServer, *, password: str | None = None, inbound_resolver=None, refresh_interval: float | None = None) -> SipLineAgent:
        self._line_seq += 1
        cfg = {
            "id": 300 + self._line_seq,
            "name": f"测试线路{self._line_seq}",
            "enabled": True,
            "mediaTransport": "rtp",
            "dialMode": "sip_rtp",
            "sipServer": "127.0.0.1",
            "sipPort": srv.sip_port,
            "username": srv.username,
            "password": password or srv.password,
        }
        agent = SipLineAgent(cfg, state=self.state, call_executor=self.executor, inbound_resolver=inbound_resolver)
        if refresh_interval is not None:
            agent._refresh_interval = refresh_interval
        self.agents.append(agent)
        await agent.start()
        return agent

    async def registered_agent(self, srv: FakeSipServer, **kw) -> SipLineAgent:
        agent = await self.agent(srv, **kw)
        await wait_until(lambda: agent.registered, timeout=3, what="SIP registration")
        return agent

    async def start_call(self) -> str:
        self._call_seq += 1
        call_uuid = f"callsip{self._call_seq:03d}"
        res = self.executor.start_call(
            call_uuid=call_uuid,
            tenant_id="1",
            script_id="101",
            graph=_sample_compiled_graph(),
            phone="10086",
            customer_name="测试客户",
            auto_customer=False,
            real_media=True,
            spawn_fn=self.spawn,
        )
        assert res["accepted"] is True
        return call_uuid

    def ended_events(self) -> list[dict]:
        return [e for e in self.events if e["type"] == "call.ended"]

    async def close(self) -> None:
        for agent in self.agents:
            await agent.stop()
        for srv in self.servers:
            await srv.stop()
        for task in list(self.bg):
            task.cancel()
        await asyncio.gather(*self.bg, return_exceptions=True)


@pytest.fixture
async def env(monkeypatch: pytest.MonkeyPatch, tmp_path: Path):
    harness = Harness(monkeypatch, tmp_path)
    try:
        yield harness
    finally:
        await harness.close()


# ==================== pure helpers ====================

def test_g711_codecs_roundtrip_like_the_reference_implementation():
    samples = np.linspace(-32768, 32767, 4096).astype("<i2").tobytes()
    codecs = (
        # encode, decode, digital silence byte, what the reference decoder yields for it
        (sip_ua.pcmu_encode, sip_ua.pcmu_decode, 0xFF, b"\x00\x00"),
        (sip_ua.pcma_encode, sip_ua.pcma_decode, 0xD5, b"\x08\x00"),
    )
    for enc, dec, silence_byte, decoded_silence in codecs:
        src = np.frombuffer(samples, dtype="<i2").astype(np.int32)
        decoded = np.frombuffer(dec(enc(samples)), dtype="<i2").astype(np.int32)
        assert np.max(np.abs(decoded - src)) <= 1024  # one quantisation step at the top segment
        small = np.abs(src) <= 1000
        assert np.max(np.abs(decoded[small] - src[small])) <= 64
        assert enc(b"\x00\x00") == bytes([silence_byte])  # digital silence
        assert dec(bytes([silence_byte])) == decoded_silence
    assert sip_ua.pcmu_encode(b"\x01") == b""  # odd byte count is ignored, never crashes
    # Classic reference vectors (Sun g711.c): µ-law of -1 is 0x7F, A-law of +8 / -8 is 0xD5 / 0x55
    assert sip_ua.pcmu_encode(struct.pack("<h", -1)) == b"\x7f"
    assert sip_ua.pcmu_decode(bytes([0x7F])) == b"\x00\x00"
    assert sip_ua.pcma_encode(struct.pack("<h", 8)) == b"\xd5" and sip_ua.pcma_encode(struct.pack("<h", -8)) == b"\x55"
    assert sip_ua.pcma_decode(bytes([0x55])) == struct.pack("<h", -8)


def test_digest_authorization_and_sip_helpers():
    challenge = f'Digest realm="test.local", nonce="{NONCE}", qop="auth", algorithm=MD5, opaque="op"'
    header = digest_authorization(challenge, "1001", "secret", "REGISTER", "sip:127.0.0.1:5060", nc="00000002", cnonce="c1")
    p = auth_params(header)
    assert (p["username"], p["nc"], p["qop"], p["opaque"], p["algorithm"]) == ("1001", "00000002", "auth", "op", "MD5")
    assert p["response"] == digest_response("1001", "secret", "test.local", "REGISTER", "sip:127.0.0.1:5060", NONCE, "00000002", "c1")

    p256 = auth_params(digest_authorization('Digest realm="r", nonce="n", qop="auth", algorithm=SHA-256', "u", "pw", "INVITE", "sip:x"))
    ha1 = hashlib.sha256(b"u:r:pw").hexdigest()
    ha2 = hashlib.sha256(b"INVITE:sip:x").hexdigest()
    assert p256["algorithm"] == "SHA-256"
    assert p256["response"] == hashlib.sha256(f"{ha1}:n:{p256['nc']}:{p256['cnonce']}:auth:{ha2}".encode()).hexdigest()

    classic = auth_params(digest_authorization('Digest realm="r", nonce="n"', "u", "pw", "BYE", "sip:y"))
    assert "qop" not in classic
    assert classic["response"] == hashlib.md5(
        f'{hashlib.md5(b"u:r:pw").hexdigest()}:n:{hashlib.md5(b"BYE:sip:y").hexdigest()}'.encode()
    ).hexdigest()

    assert sip_ua._parse_session_expires("1800;refresher=uac") == (1800, "uac")
    assert sip_ua._parse_session_expires("") == (0, "")
    assert sip_ua._uri_target("<sip:127.0.0.1:5080;lr>") == ("127.0.0.1", 5080)
    assert sip_ua._uri_target("sip:10086@example.com") == ("example.com", 5060)
    _, headers, _ = sip_ua.parse_sip_message(
        b"SIP/2.0 200 OK\r\nRecord-Route: <sip:a;lr>\r\nRecord-Route: <sip:b;lr>\r\nContact: <sip:peer@127.0.0.1:5060>\r\nContent-Length: 0\r\n\r\n"
    )
    assert sip_ua._split_headers(headers["record-route"]) == ["<sip:a;lr>", "<sip:b;lr>"]
    assert sip_ua._split_headers(headers["contact"]) == ["<sip:peer@127.0.0.1:5060>"]  # single Contact keeps its scheme
    assert sip_ua._split_headers("") == []
    assert sip_ua._bare_uri("<sip:peer@127.0.0.1:5060>") == "sip:peer@127.0.0.1:5060"
    assert sip_ua._via_branch("SIP/2.0/UDP 1.2.3.4:5;branch=z9hG4bKabc;rport\r\nSIP/2.0/UDP x") == "z9hG4bKabc"
    packet = struct.pack("!BBHII", 0x80, 0x00, 7, 1600, 42) + b"\xff" * 160
    assert parse_rtp(packet) == (0, 7, b"\xff" * 160)
    assert parse_rtp(b"\x00" * 20) is None


# ==================== registration ====================

async def test_registration_challenge_nonce_count_and_public_address(env: Harness):
    srv = await env.server()
    agent = await env.registered_agent(srv, refresh_interval=0.2)
    assert srv.event_count("register-challenged") >= 1
    assert agent.public_addr == f"127.0.0.1:{agent.local_port}"  # learned from Via received/rport
    status = agent.status_dict()
    assert status["registered"] is True and status["sipStatus"] == "registered" and status["sipError"] == ""
    assert status["localAddr"] == f"127.0.0.1:{agent.local_port}"

    # Refreshes reuse the server nonce with a strictly increasing nonce count
    await wait_until(lambda: len(srv.requests_of("REGISTER")) >= 4, timeout=3, what="REGISTER refreshes")
    counts = srv.nonce_counts
    assert len(counts) >= 3 and counts == sorted(counts) and len(set(counts)) == len(counts)
    assert counts[0] == "00000001"

    # OPTIONS keepalives from the proxy are answered
    srv.transport.sendto(  # type: ignore[union-attr]
        build_request("OPTIONS", "sip:127.0.0.1", {"Via": "SIP/2.0/UDP 127.0.0.1:1;branch=z9hG4bKopt", "From": "<sip:x@y>;tag=t", "To": "<sip:x@y>", "Call-ID": "opt-1", "CSeq": "1 OPTIONS"}),
        (agent.advertise_host, agent.local_port),
    )
    await wait_until(lambda: srv.event_count("OPTIONS-200") == 1, timeout=3, what="OPTIONS 200 OK")


async def test_registration_with_wrong_password_trips_the_circuit_breaker(env: Harness):
    srv = await env.server()
    agent = await env.agent(srv, password="wrong-password")
    await wait_until(lambda: agent.sip_status == "auth_failed", timeout=4, what="auth_failed")
    assert agent.registered is False
    assert "鉴权被拒" in agent.sip_error and agent.username in agent.sip_error
    assert srv.event_count("registered") == 0
    assert srv.event_count("register-challenged") == 4  # 1 unauthenticated + 3 rejected authorised attempts


async def test_registration_times_out_when_the_server_is_silent(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_REGISTER_TIMEOUT", "1")
    srv = await env.server()

    async def swallow(uri, h, body, addr):  # the proxy accepts nothing: no 401, no 200
        return

    srv._on_register = swallow  # type: ignore[method-assign]
    agent = await env.agent(srv)
    await wait_until(lambda: agent.sip_status == "timeout", timeout=3, what="registration timeout")
    assert agent.registered is False and "注册超时" in agent.sip_error
    assert len(srv.requests_of("REGISTER")) >= 2  # UDP retransmission before giving up


# ==================== outbound calls ====================

async def test_real_line_call_never_dials_without_a_speech_engine(env: Harness):
    srv = await env.server()
    agent = await env.registered_agent(srv)
    env.state.configs["tts"] = {"provider": "aliyun"}  # no credentials: the only thing we could play is a tone
    res = env.executor.start_call(
        call_uuid="callsip-no-tts",
        tenant_id="1",
        script_id="101",
        graph=_sample_compiled_graph(),
        phone="10086",
        customer_name="测试客户",
        auto_customer=False,
        real_media=True,
        spawn_fn=env.spawn,
    )
    assert res["accepted"] is False and "语音合成(TTS)不可用" in res["detail"]
    assert not env.executor.has_call("callsip-no-tts") and agent.dialog is None
    await asyncio.sleep(0.5)
    assert srv.requests_of("INVITE") == []  # refused before anything reached the network


async def test_outbound_call_answers_negotiates_codec_and_runs_a_conversation_turn(env: Harness, caplog: pytest.LogCaptureFixture):
    caplog.set_level(logging.INFO, logger="aicall.sip_ua")
    srv = await env.server(codec="pcmu")
    # The line prefers A-law (global default), the network answers with µ-law -> the agent must follow
    env.state.configs["sip"] = {"codec": "pcma", "rtpPortStart": 26100, "rtpPortEnd": 26120}
    agent = await env.registered_agent(srv)
    assert agent.codec == "pcma"
    assert 26100 <= agent.rtp_port <= 26120 and agent.rtp_port % 2 == 0

    call_uuid = await env.start_call()
    sip_cid = await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    dlg = agent.dialog
    assert dlg is not None
    assert dlg.codec == "pcmu"
    assert env.executor.resolve_call_uuid(sip_cid) == call_uuid
    assert env.state.active_calls[call_uuid]["externalCallId"] == sip_cid
    # Media start-up runs off the SIP receive path, so the report to the control plane follows shortly after
    await wait_until(lambda: any(e["type"] == "call.answered" for e in env.events), timeout=3, what="call.answered")

    # 407 on the first INVITE, credentials on the second; the 200 OK is ACKed as its own transaction
    assert srv.event_count("invite-challenged") == 1
    invites = srv.requests_of("INVITE")
    assert len(invites) == 2
    assert "proxy-authorization" not in invites[0]["headers"] and "proxy-authorization" in invites[1]["headers"]
    assert invites[1]["start"].startswith(f"INVITE sip:10086@127.0.0.1:{srv.sip_port} SIP/2.0")
    # The offer carries both G.711 variants (configured one first) so the network may pick either
    assert f"m=audio {agent.rtp_port} RTP/AVP 8 0 101" in invites[1]["body"]
    assert "a=rtpmap:8 PCMA/8000" in invites[1]["body"] and "a=rtpmap:0 PCMU/8000" in invites[1]["body"]
    assert srv.event_count("ack-2xx") == 1 and srv.acks[-1]["same_branch_as_invite"] is False

    # Wait for the greeting to finish playing before the "customer" speaks
    await wait_playback_idle(agent)
    opening_turns = [e for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"]
    assert opening_turns

    await srv.stream_speech()  # 500 ms of speech + 1 s of silence from the server's real RTP socket
    await wait_until(lambda: len([e for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"]) > len(opening_turns), timeout=6, what="AI reply turn")
    customer_turn = next(e for e in env.events if e["type"] == "call.turn" and e.get("role") == "customer")
    assert customer_turn["text"] == "你们学费多少钱"
    assert env.events.index(customer_turn) > env.events.index(opening_turns[-1])

    # ASR received real 20 ms PCM16 frames (320 bytes each), not raw G.711 bytes
    assert len(env.asr_inputs) == 1
    assert len(env.asr_inputs[0]) % 320 == 0 and len(env.asr_inputs[0]) >= 20 * 320 and pcm16_rms(env.asr_inputs[0]) > 100
    # ...and the customer track of the call recording was fed from RTP (640 stereo bytes per 20 ms)
    recorder = env.executor._calls[call_uuid].recorder
    assert len(recorder._frames) >= 60 * 640

    # Symmetric RTP: replies go where the server actually streams from, not to the decoy address in its SDP
    assert dlg.rtp_peer_learned and dlg.remote_rtp == srv.rtp.addr
    await wait_until(lambda: len(srv.rtp.rtp) >= 10, timeout=3, what="reply RTP")
    assert all(pt == 0 and len(payload) == 160 for _, pt, _, _, _, payload in srv.rtp.rtp)
    assert any(marker for _, _, _, _, marker, _ in srv.rtp.rtp)  # talkspurt marker on the first packet of a burst
    assert agent.rtp.stats["inPackets"] >= 60
    assert agent.rtp.stats["droppedOtherSource"] == 0

    # One call per SIP registration
    other_uuid = await env.start_call()
    with pytest.raises(RuntimeError, match="正在通话中"):
        await agent.dial_outbound("10086", other_uuid)
    await env.executor.control_call(other_uuid, "hangup")

    # Local hang-up sends BYE to the Contact of the 200 OK
    assert await agent.hangup(call_uuid) is True
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=3, what="BYE")
    assert agent.dialog is None
    bye = srv.requests_of("BYE")[0]
    assert bye["start"].startswith(f"BYE sip:peer@127.0.0.1:{srv.sip_port} SIP/2.0")
    assert "tag=" in bye["headers"]["to"] and "tag=" in bye["headers"]["from"]
    # The peer's acknowledgement of our BYE is visible in the log, tied to the call
    await wait_until(lambda: "BYE -> 200 OK" in caplog.text, timeout=3, what="logged BYE acknowledgement")
    assert f"BYE -> 200 OK (callUuid={call_uuid})" in caplog.text


async def test_outbound_rejection_is_acked_and_reported_to_the_control_plane(env: Harness):
    srv = await env.server()
    srv.invite_mode = "reject"
    srv.reject_code = 486
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    sip_cid = await agent.dial_outbound("10086", call_uuid)

    await wait_until(lambda: env.ended_events(), timeout=5, what="call.ended")
    ended = env.ended_events()[0]
    assert ended["callUuid"] == call_uuid and "486" in ended["endReason"]
    assert agent.dialog is None
    assert call_uuid not in env.state.active_calls and not env.executor.has_call(call_uuid)
    assert not any(e["type"] == "call.answered" for e in env.events)
    # Non-2xx final response: the ACK stays inside the INVITE transaction (same branch)
    assert srv.event_count("invite-challenged") == 1
    assert srv.acks[-1]["callId"] == sip_cid and srv.acks[-1]["same_branch_as_invite"] is True
    assert srv.event_count("ack-2xx") == 0


async def test_invite_is_retransmitted_when_udp_packets_are_lost(env: Harness):
    srv = await env.server()
    srv.drop_invites = 2
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=6, what="answer after retransmission")
    assert srv.event_count("invite-dropped") == 2
    assert len(srv.requests_of("INVITE")) == 4  # 2 dropped retransmissions + challenged + authorised


async def test_unanswered_call_is_cancelled_and_reported(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_INVITE_TIMEOUT", "1.2")
    srv = await env.server()
    srv.invite_mode = "ring_forever"
    srv.challenge_invite = False
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    started = time.monotonic()
    sip_cid = await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: env.ended_events(), timeout=5, what="ring timeout")
    assert 1.0 <= time.monotonic() - started <= 3.5
    assert "无应答" in env.ended_events()[0]["endReason"]
    assert agent.dialog is None and not env.executor.has_call(call_uuid)

    await wait_until(lambda: srv.event_count("cancelled") == 1, timeout=3, what="CANCEL")
    cancel = srv.requests_of("CANCEL")[0]
    invite = srv.requests_of("INVITE")[0]
    assert cancel["headers"]["cseq"] == invite["headers"]["cseq"].replace("INVITE", "CANCEL")
    assert cancel["headers"]["call-id"] == sip_cid
    assert srv.event_count("invite-487-sent") == 1
    # ...and the 487 that answers our INVITE is acknowledged, so the server stops resending it
    await wait_until(lambda: any(a["same_branch_as_invite"] for a in srv.acks), timeout=3, what="ACK for the 487")
    assert srv.event_count("ack-2xx") == 0


async def test_silent_server_times_out_the_invite_transaction(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setattr(sip_ua, "SIP_TX_TIMEOUT", 1.0)
    srv = await env.server()
    srv.invite_mode = "silent"
    srv.challenge_invite = False
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: env.ended_events(), timeout=5, what="transaction timeout")
    assert "SIP 服务器无应答" in env.ended_events()[0]["endReason"]
    assert len(srv.requests_of("INVITE")) == 2  # sent + one retransmission before the 1 s deadline
    assert srv.requests_of("CANCEL") == []


async def test_late_answer_after_cancel_is_released_with_ack_and_bye(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_INVITE_TIMEOUT", "1.0")
    srv = await env.server()
    srv.invite_mode = "ring_forever"
    srv.challenge_invite = False
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    sip_cid = await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: srv.event_count("cancelled") == 1, timeout=5, what="CANCEL")

    srv.answer_call(sip_cid)  # the callee picked up right as we gave up
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="BYE for the late answer")
    assert srv.event_count("ack-2xx") == 1
    assert len(env.ended_events()) == 1  # exactly one call.ended: the timeout, not a second one for the late answer
    assert agent.dialog is None


async def test_peer_hangup_is_acknowledged_and_ends_the_session(env: Harness):
    srv = await env.server()
    srv.peer_bye_after = 0.4
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: env.ended_events(), timeout=6, what="peer hangup")
    assert env.ended_events()[0]["endReason"] == "对端挂断"
    await wait_until(lambda: srv.event_count("BYE-200") == 1, timeout=3, what="200 OK for the peer's BYE")
    assert agent.dialog is None
    assert not env.executor.has_call(call_uuid) and call_uuid not in env.state.active_calls
    assert agent.rtp._muted is True  # nothing else leaves the line once the call is gone
    assert await agent.hangup(call_uuid) is False


async def test_challenged_bye_is_retried_with_credentials(env: Harness):
    srv = await env.server()
    srv.challenge_bye = True
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="authenticated BYE")
    assert srv.event_count("bye-challenged") == 1
    byes = srv.requests_of("BYE")
    assert len(byes) == 2 and "proxy-authorization" not in byes[0]["headers"] and "proxy-authorization" in byes[1]["headers"]


async def test_bye_that_is_never_answered_is_reported_in_the_log(env: Harness, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture):
    monkeypatch.setattr(sip_ua, "SIP_TX_TIMEOUT", 1.0)
    srv = await env.server()
    srv.drop_bye = True  # a peer that swallows BYE would otherwise leave the hang-up looking successful
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    sip_cid = agent.dialog.sip_call_id
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    assert await agent.hangup(call_uuid) is True
    await wait_until(lambda: "no response to BYE" in caplog.text, timeout=4, what="BYE timeout warning")
    assert f"no response to BYE within 1s (callId={sip_cid})" in caplog.text


async def test_bye_and_ack_follow_a_loose_record_route(env: Harness):
    srv = await env.server()
    srv.record_route = True
    route = f"<sip:127.0.0.1:{srv.sip_port};lr>"
    peer = f"sip:peer@127.0.0.1:{srv.sip_port}"
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    assert agent.dialog.route_set == [route]
    # Loose routing: the remote target stays the Request-URI and the proxy travels in a Route header
    assert srv.acks[-1]["uri"] == peer and srv.acks[-1]["route"] == route

    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="routed BYE")
    bye = srv.requests_of("BYE")[0]
    assert bye["start"].startswith(f"BYE {peer} SIP/2.0") and bye["headers"]["route"] == route


async def test_bye_and_ack_follow_a_strict_record_route(env: Harness):
    srv = await env.server()
    srv.record_route_strict = True
    proxy = f"<sip:127.0.0.1:{srv.sip_port}>"
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    # Strict routing: the proxy becomes the Request-URI and the remote target moves to the end of the Route set
    assert agent.dialog.route_set == [proxy]
    assert srv.acks[-1]["uri"] == f"sip:127.0.0.1:{srv.sip_port}"
    assert srv.acks[-1]["route"] == f"<sip:peer@127.0.0.1:{srv.sip_port}>"

    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="routed BYE")
    bye = srv.requests_of("BYE")[0]
    assert bye["start"].startswith(f"BYE sip:127.0.0.1:{srv.sip_port} SIP/2.0")
    assert bye["headers"]["route"] == f"<sip:peer@127.0.0.1:{srv.sip_port}>"


async def test_challenged_bye_through_a_record_route_set_is_authenticated(env: Harness):
    srv = await env.server()
    srv.record_route = True
    srv.challenge_bye = True
    route = f"<sip:127.0.0.1:{srv.sip_port};lr>"
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")

    await agent.hangup(call_uuid)
    # The digest must be computed over the Request-URI the BYE actually carries, or the proxy rejects it forever
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="authenticated BYE")
    assert srv.event_count("bye-challenged") == 1
    byes = srv.requests_of("BYE")
    assert len(byes) == 2
    assert byes[1]["start"].startswith(f"BYE sip:peer@127.0.0.1:{srv.sip_port} SIP/2.0") and byes[1]["headers"]["route"] == route


async def test_redirect_response_fails_the_call_instead_of_leaving_it_hanging(env: Harness):
    srv = await env.server()
    srv.invite_mode = "redirect"
    srv.challenge_invite = False
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)

    await wait_until(lambda: env.ended_events(), timeout=4, what="redirect failure")
    assert "被重定向 (302" in env.ended_events()[0]["endReason"]
    assert agent.dialog is None and not env.executor.has_call(call_uuid)
    assert srv.event_count("ack-non2xx") == 1 and srv.acks[-1]["same_branch_as_invite"] is True


async def test_session_refresh_keeps_the_route_set_and_follows_a_media_move(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_SESSION_REFRESH_MIN", "0.3")
    srv = await env.server()
    srv.record_route = True
    srv.refresh_moves_rtp = True
    srv.session_expires = 4  # the session timer is refreshed halfway through its lifetime
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    dlg = agent.dialog
    assert (dlg.session_expires, dlg.session_refresher) == (4, "uac")
    route_set = list(dlg.route_set)

    await wait_until(lambda: srv.event_count("re-invite-answered") == 1, timeout=5, what="session refresh")
    refresh = srv.requests_of("INVITE")[-1]
    assert refresh["start"].startswith(f"INVITE sip:peer@127.0.0.1:{srv.sip_port} SIP/2.0")
    assert refresh["headers"]["route"] == route_set[0]
    # The peer moved its media in the refresh answer: follow it and re-learn where it now streams from
    await wait_until(lambda: srv.event_count("refresh-moved-media") == 1 and dlg.remote_rtp == srv.moved_media.addr, timeout=4, what="media move")
    assert dlg.rtp_peer_learned is False
    # A refresh answer carries no Record-Route: the dialog keeps the route set it was established with
    assert dlg.route_set == route_set
    await wait_until(lambda: srv.event_count("ack-2xx") >= 2, timeout=3, what="ACK for the refresh")
    assert dlg.answered and env.ended_events() == []
    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="BYE")


async def test_rejected_session_refresh_does_not_drop_a_working_call(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_SESSION_REFRESH_MIN", "0.3")
    srv = await env.server()
    srv.challenge_refresh = "always"  # the proxy keeps refusing our credentials for in-dialog requests
    srv.session_expires = 4
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")

    await wait_until(lambda: srv.event_count("refresh-challenged") >= 2, timeout=7, what="rejected refreshes")
    assert len(srv.requests_of("INVITE")) == 4  # initial + authorised, then refresh + authorised retry
    assert agent.dialog is not None and agent.dialog.answered
    assert env.ended_events() == []
    # The call is still fully usable afterwards
    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="BYE")


async def test_speech_that_arrives_during_a_turn_waits_for_the_next_one(env: Harness):
    srv = await env.server()
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)

    gate = asyncio.Event()
    env.asr_gate = gate
    await srv.stream_speech()  # first utterance: its recognition blocks on the gate
    await wait_until(lambda: len(env.asr_inputs) == 1, timeout=4, what="first utterance")
    await srv.stream_speech()  # second utterance arrives while the first turn is still being processed
    await asyncio.sleep(0.3)
    assert len(env.asr_inputs) == 1

    gate.set()
    await wait_until(lambda: len(env.asr_inputs) == 2, timeout=6, what="queued second utterance")
    texts = [e["text"] for e in env.events if e["type"] == "call.turn" and e.get("role") == "customer"]
    assert texts == ["你们学费多少钱", "你们学费多少钱"]
    await agent.hangup(call_uuid)


async def test_call_ends_when_the_peer_stops_sending_rtp(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_RTP_INACTIVITY", "1.2")
    srv = await env.server()  # answers, but never sends a single RTP packet (its BYE would never reach us either)
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    answered_at = time.monotonic()

    await wait_until(lambda: env.ended_events(), timeout=6, what="media inactivity")
    assert "对端媒体中断" in env.ended_events()[0]["endReason"]
    assert time.monotonic() - answered_at >= 1.2
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=3, what="BYE for the dead call")
    assert agent.dialog is None and not env.executor.has_call(call_uuid)


async def test_flowing_media_keeps_the_call_up(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.setenv("AICALL_SIP_RTP_INACTIVITY", "1.2")
    srv = await env.server()
    srv.silence_after_answer = 6.0  # a silent but alive phone line: comfort RTP every 400 ms
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")

    await asyncio.sleep(3.5)
    assert env.ended_events() == [] and agent.dialog is not None
    assert agent.rtp.stats["inPackets"] >= 5 and len(env.asr_inputs) == 0  # silence is liveness, not speech
    await agent.hangup(call_uuid)
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=4, what="BYE")


async def test_registration_advertises_the_public_address_and_port_the_server_observed(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.delenv("AICALL_SIP_ADVERTISE_HOST")  # no fixed address: learn it from the registrar
    srv = await env.server()
    srv.fake_rport = 33333  # the NAT rewrote our source port
    agent = await env.registered_agent(srv, refresh_interval=0.2)
    assert agent.public_addr == "127.0.0.1:33333"
    # Later REGISTERs put the observed ip:port in the Contact, so server-originated requests can reach us
    await wait_until(lambda: len(srv.requests_of("REGISTER")) >= 4, timeout=3, what="REGISTER refreshes")
    assert srv.requests_of("REGISTER")[-1]["headers"]["contact"] == "<sip:1001@127.0.0.1:33333>"
    assert agent.status_dict()["contact"] == "<sip:1001@127.0.0.1:33333>"


async def test_reconfiguring_a_line_ends_its_live_call_exactly_once(env: Harness):
    srv = await env.server()
    line = {"id": 778, "name": "通话中改配置", "enabled": True, "mediaTransport": "rtp", "dialMode": "sip_rtp", "sipServer": "127.0.0.1", "sipPort": srv.sip_port, "username": "1001", "password": "secret"}
    manager = SipLineManager(state=env.state, call_executor=env.executor)
    await manager.reconcile([dict(line)])
    agent = manager._agents[778]
    await wait_until(lambda: agent.registered, timeout=3, what="SIP registration")
    call_uuid = await env.start_call()
    await manager.dial_outbound(778, "10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")

    line["name"] = "通话中改配置-新"
    line["mediaTransport"] = "hybrid"  # a setting the agent must be rebuilt for
    await manager.reconcile([dict(line)])
    assert [e["endReason"] for e in env.ended_events()] == ["线路配置变更或语音执行面重启，通话已结束"]
    assert not env.executor.has_call(call_uuid) and call_uuid not in env.state.active_calls
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=3, what="BYE")

    replacement = manager._agents[778]
    assert replacement is not agent and replacement.name == "通话中改配置-新"
    await wait_until(lambda: replacement.registered, timeout=3, what="re-registration")
    await manager.stop_all()


async def test_stopping_the_agent_releases_the_call_and_unregisters(env: Harness):
    srv = await env.server()
    agent = await env.registered_agent(srv)
    call_uuid = await env.start_call()
    await agent.dial_outbound("10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await agent.stop()
    await wait_until(lambda: srv.event_count("unregistered") == 1 and srv.event_count("bye-ok") == 1, timeout=3, what="BYE + unregister")
    assert srv.requests_of("REGISTER")[-1]["headers"]["expires"] == "0"
    assert agent.registered is False and agent.dialog is None
    # A line that goes away under a live call must not leave the session talking on the control plane
    assert [e["endReason"] for e in env.ended_events()] == ["线路配置变更或语音执行面重启，通话已结束"]
    assert not env.executor.has_call(call_uuid)


# ==================== human handover ====================

async def test_handover_mutes_the_ai_but_agent_audio_plays_and_resume_restores(env: Harness):
    srv = await env.server()
    line = {"id": 777, "name": "接管测试线路", "enabled": True, "mediaTransport": "rtp", "dialMode": "sip_rtp", "sipServer": "127.0.0.1", "sipPort": srv.sip_port, "username": "1001", "password": "secret"}
    manager = SipLineManager(state=env.state, call_executor=env.executor)
    await manager.reconcile([line])
    agent = manager._agents[777]
    await wait_until(lambda: agent.registered, timeout=3, what="SIP registration")
    assert manager.status_snapshot()["777"]["registered"] is True

    call_uuid = await env.start_call()
    sip_cid = await manager.dial_outbound(777, "10086", call_uuid)
    await wait_until(lambda: agent.dialog is not None and agent.dialog.answered, timeout=5, what="call answer")
    await wait_playback_idle(agent)

    # Human takeover: the engine is muted and the line stops playing AI audio
    await env.executor.control_call(call_uuid, "handover")
    assert manager.mute_call(call_uuid) is True and agent.rtp._muted is True
    sent = agent.rtp.stats["outPackets"]
    agent.rtp.send_pcm(b"\x00\x01" * 1600)
    await asyncio.sleep(0.3)
    assert agent.rtp.stats["outPackets"] == sent

    # ...but the human agent's voice still reaches the line (3200 bytes = 200 ms = 10 RTP frames)
    assert manager.send_agent_audio(call_uuid, b"\x00\x01" * 1600) is True
    await wait_until(lambda: agent.rtp.stats["outPackets"] >= sent + 10, timeout=3, what="agent audio on the line")

    # Customer speech is transcribed during the takeover, but the AI stays out of it
    ai_turns = [e for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"]
    await srv.stream_speech(voiced_packets=25, silent_packets=50)
    await wait_until(lambda: any(e["type"] == "call.turn" and e.get("role") == "customer" for e in env.events), timeout=6, what="customer turn")
    await asyncio.sleep(0.3)
    assert [e for e in env.events if e["type"] == "call.turn" and e.get("role") == "ai"] == ai_turns
    assert len(env.asr_inputs) == 1

    # Handing the call back: the line unmutes and AI audio flows again
    await env.executor.control_call(call_uuid, "resume_ai")
    assert manager.resume_call(call_uuid) is True and agent.rtp._muted is False
    sent = agent.rtp.stats["outPackets"]
    agent.rtp.send_pcm(b"\x00\x01" * 1600)
    await wait_until(lambda: agent.rtp.stats["outPackets"] >= sent + 5, timeout=3, what="AI audio after resume")

    assert await manager.hangup_call(call_uuid) is True
    await wait_until(lambda: srv.event_count("bye-ok") == 1, timeout=3, what="BYE")


# ==================== inbound calls ====================

async def test_inbound_call_is_answered_streamed_and_released(env: Harness):
    srv = await env.server()
    gate = {"accept": False}
    resolved: list[tuple[str, str, str]] = []

    async def resolver(external_call_id: str, ext: str, peer: str) -> str:
        resolved.append((external_call_id, ext, peer))
        if not gate["accept"]:
            return ""
        call_uuid = await env.start_call()
        env.executor.bind_external_alias(call_uuid, external_call_id)
        return call_uuid

    agent = await env.registered_agent(srv, inbound_resolver=resolver)
    agent_addr = (agent.advertise_host, agent.local_port)

    refused = srv.send_invite(agent_addr, from_user="13911112222")
    await wait_until(lambda: srv.event_count("INVITE-480") == 1, timeout=3, what="480 when no session can be matched")
    assert agent.dialog is None

    gate["accept"] = True
    cid = srv.send_invite(agent_addr, from_user="13911112222")
    await wait_until(lambda: srv.event_count("INVITE-200") == 1, timeout=5, what="200 OK to the inbound INVITE")
    assert resolved == [(refused, "1001", "13911112222"), (cid, "1001", "13911112222")]
    assert srv.event_count("INVITE-100") == 2 and srv.event_count("INVITE-180") == 1  # 100 Trying precedes every resolution
    assert agent.dialog.direction == "inbound" and agent.dialog.answered
    srv.send_ack_for(cid)

    # A second inbound call while this line is busy is rejected
    srv.send_invite(agent_addr, from_user="13933334444")
    await wait_until(lambda: srv.event_count("INVITE-486") == 1, timeout=3, what="486 Busy Here")

    await wait_until(lambda: any(e["type"] == "call.answered" for e in env.events), timeout=3, what="call.answered")
    await wait_until(lambda: len(srv.rtp.rtp) >= 5, timeout=3, what="greeting RTP to the caller")  # arrives at the address we offered

    srv.send_bye(cid)
    await wait_until(lambda: env.ended_events(), timeout=4, what="peer hangup")
    assert env.ended_events()[0]["endReason"] == "对端挂断"
    await wait_until(lambda: srv.event_count("BYE-200") == 1, timeout=3, what="200 OK for BYE")
    assert agent.dialog is None


async def test_inbound_cancel_during_session_matching_is_honoured(env: Harness):
    srv = await env.server()
    gate = asyncio.Event()
    resolved_call: list[str] = []

    async def slow_resolver(external_call_id: str, ext: str, peer: str) -> str:
        await gate.wait()  # the control plane takes a moment to match the caller with a session
        call_uuid = await env.start_call()
        env.executor.bind_external_alias(call_uuid, external_call_id)
        resolved_call.append(call_uuid)
        return call_uuid

    agent = await env.registered_agent(srv, inbound_resolver=slow_resolver)
    agent_addr = (agent.advertise_host, agent.local_port)
    cid = srv.send_invite(agent_addr)
    await wait_until(lambda: srv.event_count("INVITE-100") == 1, timeout=3, what="100 Trying")

    srv.send_cancel(cid)  # the caller hangs up while we are still matching
    await wait_until(lambda: srv.event_count("CANCEL-200") == 1, timeout=3, what="200 OK for CANCEL")
    gate.set()
    # We must not "answer" a call that was already withdrawn, and the session we created must be released
    await wait_until(lambda: srv.event_count("INVITE-487") == 1, timeout=4, what="487 after the CANCEL")
    assert agent.dialog is None and srv.event_count("INVITE-200") == 0
    assert [e["endReason"] for e in env.ended_events()] == ["对端取消呼叫"]
    assert resolved_call and not env.executor.has_call(resolved_call[0])


# ==================== manager & configuration ====================

async def test_manager_uses_global_sip_defaults_and_restarts_on_config_change(env: Harness, monkeypatch: pytest.MonkeyPatch):
    monkeypatch.delenv("AICALL_SIP_ADVERTISE_HOST")  # exercise the configured advertiseHost instead of the env override
    srv = await env.server()
    env.state.configs["sip"] = {
        "serverHost": "127.0.0.1", "serverPort": srv.sip_port, "codec": "pcma",
        "rtpPortStart": 26200, "rtpPortEnd": 26204, "autoAdvertise": False, "advertiseHost": "127.0.0.1",
    }
    lines = [
        {"id": 501, "name": "全局默认线路", "enabled": True, "mediaTransport": "rtp", "dialMode": "sip_rtp", "username": "1001", "password": "secret"},
        {"id": 502, "name": "WS 线路", "enabled": True, "mediaTransport": "ws", "dialMode": "chitu_ws", "username": "1002", "password": "x"},
        {"id": 503, "name": "停用线路", "enabled": False, "mediaTransport": "rtp", "dialMode": "sip_rtp", "username": "1003", "password": "x", "sipServer": "127.0.0.1", "sipPort": srv.sip_port},
    ]
    manager = SipLineManager(state=env.state, call_executor=env.executor)
    await manager.reconcile(lines)
    assert set(manager._agents) == {501}
    agent = manager._agents[501]
    await wait_until(lambda: agent.registered, timeout=3, what="SIP registration")
    assert agent.server == ("127.0.0.1", srv.sip_port)
    assert agent.codec == "pcma" and 26200 <= agent.rtp_port <= 26204
    assert agent.advertise_host == "127.0.0.1" and agent.fixed_advertise == "127.0.0.1"  # manual address, no auto-detect

    with pytest.raises(RuntimeError, match="未就绪"):
        await manager.dial_outbound(502, "10086", "none")
    agent.registered = False
    with pytest.raises(RuntimeError, match="尚未注册成功"):
        await manager.dial_outbound(501, "10086", "none")
    agent.registered = True

    # Unchanged configuration keeps the live agent (no needless re-registration)
    await manager.reconcile([dict(l) for l in lines])
    assert manager._agents[501] is agent

    # A codec change in the global defaults replaces the agent and re-registers it
    env.state.configs["sip"]["codec"] = "pcmu"
    await manager.reconcile(lines)
    replacement = manager._agents[501]
    assert replacement is not agent and replacement.codec == "pcmu" and agent._stopped is True
    await wait_until(lambda: replacement.registered, timeout=3, what="re-registration")

    # Disabling the line tears its agent down
    lines[0]["enabled"] = False
    await manager.reconcile(lines)
    assert manager._agents == {} and replacement._stopped is True and manager.status_snapshot() == {}
    assert srv.event_count("unregistered") >= 2


# ==================== RTP protocol in isolation ====================

async def test_rtp_protocol_pacing_marker_mute_keepalive_and_symmetric_learning():
    loop = asyncio.get_running_loop()
    peer, other = PacketSink(), PacketSink()
    await loop.create_datagram_endpoint(lambda: peer, local_addr=("127.0.0.1", 0))
    await loop.create_datagram_endpoint(lambda: other, local_addr=("127.0.0.1", 0))
    uplink: list[bytes] = []
    stub = SimpleNamespace(
        name="stub",
        media_transport="rtp",
        rtp_keepalive_sec=0.2,
        state=SimpleNamespace(active_media_streams={}, configs={}),
        call_executor=SimpleNamespace(append_uplink_pcm=lambda call_uuid, pcm: uplink.append(pcm)),
        dialog=None,
    )
    proto = SipRtpProtocol(stub)
    transport, _ = await loop.create_datagram_endpoint(lambda: proto, local_addr=("127.0.0.1", 0))
    proto_addr = transport.get_extra_info("sockname")
    dlg = SimpleNamespace(codec="pcmu", answered=True, ending=False, call_uuid="c1", remote_rtp=peer.addr, early_remote_rtp=None, rtp_peer_learned=False)
    stub.dialog = dlg
    proto.reset_for_call()
    try:
        # 60 ms of audio leaves as three 20 ms packets, paced in real time, marker on the talkspurt start
        proto.send_pcm(b"\x00\x01" * 480)
        await wait_until(lambda: len(peer.datagrams) >= 13, timeout=3, what="speech frames followed by silence")
        assert peer.datagrams[2][2] - peer.datagrams[0][2] >= 0.03
        for data, addr, _ in peer.datagrams:
            assert addr == proto_addr
            pt, seq, payload = parse_rtp(data)
            assert pt == 0 and len(payload) == 160
        # Once answered the stream never stops: silence frames follow the speech at the same 20 ms pace, on the same
        # sequence and clock, without a marker (the clock counts samples whatever the timer granularity)
        assert all(parse_rtp(d[0])[2] == b"\xff" * 160 for d in peer.datagrams[3:])
        assert [bool(d[0][1] & 0x80) for d in peer.datagrams[:3]] == [True, False, False]
        assert not any(d[0][1] & 0x80 for d in peer.datagrams[3:])
        seqs = [parse_rtp(d[0])[1] for d in peer.datagrams]
        assert seqs == list(range(seqs[0], seqs[0] + len(seqs)))
        ts = [int.from_bytes(d[0][4:8], "big") for d in peer.datagrams]
        assert all(b - a == 160 for a, b in zip(ts, ts[1:]))
        rate = (len(peer.datagrams) - 3) / max(peer.datagrams[-1][2] - peer.datagrams[2][2], 1e-6)
        assert 30 < rate < 90  # about one silence frame every 20 ms

        # Muted: AI audio is dropped; a forced (human agent) burst still plays
        proto.mute()
        await asyncio.sleep(0.1)  # the stream never stops, so let the frames already on the wire land first
        sent = len(peer.datagrams)
        proto.send_pcm(b"\x00\x01" * 320)
        await asyncio.sleep(0.15)
        assert len(peer.datagrams) == sent
        proto.send_pcm(b"\x00\x01" * 320, force=True)
        await wait_until(lambda: len(peer.datagrams) >= sent + 2, timeout=2, what="forced audio")

        # Idle silence keepalive keeps NAT pinholes open
        proto.unmute()
        proto.start_keepalive()
        sent = len(peer.datagrams)
        await wait_until(lambda: len(peer.datagrams) >= sent + 2, timeout=2, what="keepalive frames")
        frame = peer.datagrams[-1][0]
        assert parse_rtp(frame)[2] == b"\xff" * 160 and not frame[1] & 0x80
        proto.stop_keepalive()

        # Symmetric RTP: lock onto the real source even though the SDP pointed elsewhere; ignore other sources
        dlg.remote_rtp = other.addr
        silence = struct.pack("!BBHII", 0x80, 0x00, 1, 0, 7) + b"\xff" * 160  # G.711 digital silence, 160 bytes = 20 ms
        peer.transport.sendto(silence, proto_addr)  # type: ignore[union-attr]
        await wait_until(lambda: dlg.rtp_peer_learned, timeout=2, what="peer learning")
        assert dlg.remote_rtp == peer.addr
        await wait_until(lambda: uplink, timeout=2, what="uplink PCM")
        await asyncio.sleep(0.1)
        assert len(uplink) == 1 and uplink[0] == bytes(320)  # decoded to 20 ms of PCM16, not raw G.711
        other.transport.sendto(silence, proto_addr)  # type: ignore[union-attr]
        await asyncio.sleep(0.15)
        assert proto.stats["droppedOtherSource"] == 1 and len(uplink) == 1
        assert proto.stats["inPackets"] == 1

        # Early media before the answer is never transcribed
        dlg.answered = False
        dlg.rtp_peer_learned = False
        dlg.early_remote_rtp = None
        peer.transport.sendto(silence, proto_addr)  # type: ignore[union-attr]
        await asyncio.sleep(0.1)
        assert len(uplink) == 1 and dlg.early_remote_rtp == peer.addr
        assert proto.stats["inPackets"] == 1
    finally:
        await proto.stop()
        for sink in (peer, other):
            sink.transport.abort()  # type: ignore[union-attr]
