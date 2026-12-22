"""Loopback fake SIP proxy + RTP peer for the SIP user-agent tests (127.0.0.1 only, UDP).

Behaviours are driven by plain attributes so each test can shape the network:
  challenge_register / challenge_invite / challenge_bye   -> answer 407 until a valid Digest header arrives
  invite_mode: answer | reject | ring_forever | silent
  drop_invites                -> silently discard the first N INVITEs (retransmission test)
  record_route                -> add Record-Route to the 200 OK (Route-set test)
  sdp_from_decoy              -> advertise a decoy RTP address while streaming from another socket (symmetric RTP test)
"""
from __future__ import annotations

import asyncio
import hashlib
import re
import struct
import time
from typing import Any

import numpy as np

from app.sip_ua import pcma_encode, pcmu_encode, parse_rtp, parse_sip_message

NONCE = "nonce-0123456789abcdef"


def auth_params(value: str) -> dict[str, str]:
    return {k.lower(): (q if q != "" else u) for k, q, u in re.findall(r'(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))', value or "")}


def digest_response(username: str, password: str, realm: str, method: str, uri: str, nonce: str, nc: str, cnonce: str) -> str:
    ha1 = hashlib.md5(f"{username}:{realm}:{password}".encode()).hexdigest()
    ha2 = hashlib.md5(f"{method}:{uri}".encode()).hexdigest()
    return hashlib.md5(f"{ha1}:{nonce}:{nc}:{cnonce}:auth:{ha2}".encode()).hexdigest()


def build_request(method: str, uri: str, headers: dict[str, str], body: str = "") -> bytes:
    body_bytes = body.encode()
    head = "\r\n".join([
        f"{method} {uri} SIP/2.0",
        *[f"{k}: {v}" for k, v in headers.items()],
        f"Content-Length: {len(body_bytes)}",
        "",
        "",
    ])
    return head.encode() + body_bytes


class PacketSink(asyncio.DatagramProtocol):
    """Plain UDP endpoint that records every datagram it receives."""

    def __init__(self) -> None:
        self.transport: asyncio.DatagramTransport | None = None
        self.datagrams: list[tuple[bytes, tuple[str, int], float]] = []

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        self.datagrams.append((data, addr, time.monotonic()))

    @property
    def addr(self) -> tuple[str, int]:
        return self.transport.get_extra_info("sockname")  # type: ignore[union-attr]


class _RtpSink(PacketSink):
    def __init__(self) -> None:
        super().__init__()
        # (source, payload type, seq, timestamp, marker, payload bytes)
        self.rtp: list[tuple[tuple[str, int], int, int, int, bool, bytes]] = []

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        super().datagram_received(data, addr)
        parsed = parse_rtp(data)
        if parsed is not None:
            pt, seq, payload = parsed
            marker = bool(data[1] & 0x80)
            ts = int.from_bytes(data[4:8], "big")
            self.rtp.append((addr, pt, seq, ts, marker, payload))


class FakeSipServer(asyncio.DatagramProtocol):
    def __init__(self, *, username: str = "1001", password: str = "secret", realm: str = "test.local", codec: str = "pcmu") -> None:
        self.username = username
        self.password = password
        self.realm = realm
        self.codec = codec  # codec the server answers with
        self.transport: asyncio.DatagramTransport | None = None
        self.sip_addr: tuple[str, int] = ("127.0.0.1", 0)
        self.rtp = _RtpSink()
        self.decoy = _RtpSink()
        self.moved_media = _RtpSink()

        self.challenge_register = True
        self.challenge_invite = True
        self.challenge_bye = False
        self.drop_bye = False
        self.challenge_refresh = False
        self.refresh_moves_rtp = False
        self.invite_mode = "answer"
        self.reject_code = 486
        self.drop_invites = 0
        self.answer_delay = 0.2
        self.send_early_sdp = False
        self.record_route = False
        self.record_route_strict = False  # Record-Route without ";lr" (strict routing)
        self.sdp_from_decoy = True
        self.peer_bye_after = 0.0
        self.stream_speech_on_answer = False
        self.fake_rport = 0  # when set, reported to the agent as the source port we saw (NAT port rewriting)
        self.session_expires = 1800  # Session-Expires the server answers with
        self.silence_after_answer = 0.0  # seconds of continuous silent RTP after answering (keeps the call alive)

        self.requests: list[dict[str, Any]] = []
        self.events: list[str] = []
        self.nonce_counts: list[str] = []
        self.acks: list[dict[str, Any]] = []
        self.dialogs: dict[str, dict[str, Any]] = {}     # call-id -> server-side view of an outbound (agent-originated) call
        self.invite_branches: dict[str, list[str]] = {}  # call-id -> branches of every INVITE we received for it
        self.server_dialogs: dict[str, dict[str, Any]] = {}  # call-id -> calls the server originated (inbound to the agent)
        self._tasks: set[asyncio.Task] = set()

    # ---------- lifecycle ----------

    async def start(self) -> None:
        loop = asyncio.get_running_loop()
        transport, _ = await loop.create_datagram_endpoint(lambda: self, local_addr=("127.0.0.1", 0))
        self.transport = transport  # type: ignore[assignment]
        self.sip_addr = transport.get_extra_info("sockname")
        await loop.create_datagram_endpoint(lambda: self.rtp, local_addr=("127.0.0.1", 0))
        await loop.create_datagram_endpoint(lambda: self.decoy, local_addr=("127.0.0.1", 0))
        await loop.create_datagram_endpoint(lambda: self.moved_media, local_addr=("127.0.0.1", 0))

    async def stop(self) -> None:
        for task in list(self._tasks):
            task.cancel()
        self._tasks.clear()
        for sink in (self.transport, self.rtp.transport, self.decoy.transport, self.moved_media.transport):
            if sink:
                sink.abort()

    @property
    def sip_port(self) -> int:
        return int(self.sip_addr[1])

    # ---------- helpers for tests ----------

    def requests_of(self, method: str) -> list[dict[str, Any]]:
        return [r for r in self.requests if r["method"] == method]

    def event_count(self, event: str) -> int:
        return self.events.count(event)

    # ---------- packet handling ----------

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        start, h, body = parse_sip_message(data)
        if not start:
            return
        self.requests.append({"method": start.split(" ", 1)[0] if not start.startswith("SIP/2.0") else "", "start": start, "headers": dict(h), "body": body, "from": addr})
        task = asyncio.create_task(self._handle(start, h, body, addr))
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    def error_received(self, exc: Exception) -> None:  # pragma: no cover - loopback never errors
        pass

    async def _handle(self, start: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        if start.startswith("SIP/2.0 "):
            method = h.get("cseq", "").split()[-1].upper()
            code = start.split(" ")[1]
            self.events.append(f"{method}-{code}")
            if method == "INVITE" and code.startswith("2"):
                sd = self.server_dialogs.setdefault(h.get("call-id", ""), {})
                sd["agent_to"] = h.get("to", "")
                sd["sdp"] = body  # the agent's SDP answer tells us where to send our RTP
            return
        method = start.split(" ", 1)[0]
        uri = start.split(" ")[1] if " " in start else ""
        handler = getattr(self, f"_on_{method.lower()}", None)
        if handler is not None:
            await handler(uri, h, body, addr)

    def _auth_ok(self, h: dict[str, str], method: str, uri: str) -> bool:
        auth = h.get("proxy-authorization", "")
        if not auth:
            return False
        p = auth_params(auth)
        if p.get("username") != self.username or p.get("nonce") != NONCE or p.get("qop") != "auth":
            return False
        nc, cnonce = p.get("nc", ""), p.get("cnonce", "")
        expected = digest_response(self.username, self.password, self.realm, method, uri, NONCE, nc, cnonce)
        if p.get("response") != expected:
            return False
        self.nonce_counts.append(nc)
        return True

    def _challenge(self) -> dict[str, str]:
        return {"Proxy-Authenticate": f'Digest realm="{self.realm}", nonce="{NONCE}", qop="auth", algorithm=MD5'}

    def _send_response(
        self,
        code: int,
        reason: str,
        h: dict[str, str],
        addr: tuple[str, int],
        *,
        body: str = "",
        extra: dict[str, str] | None = None,
        to_tag: str | None = None,
        received: bool = False,
    ) -> None:
        via = h.get("via", "")
        if received:
            # mirror what a real proxy does behind NAT: tell the client what source it actually saw
            observed = self.fake_rport or addr[1]
            via = re.sub(r";rport(?![=\w])", f";received=127.0.0.1;rport={observed}", via.split("\r\n")[0], count=1)
        to_val = h.get("to", "")
        if to_tag and "tag=" not in to_val:
            to_val = f"{to_val};tag={to_tag}"
        head = "\r\n".join([
            f"SIP/2.0 {code} {reason}",
            f"Via: {via}",
            f"From: {h.get('from', '')}",
            f"To: {to_val}",
            f"Call-ID: {h.get('call-id', '')}",
            f"CSeq: {h.get('cseq', '')}",
            "User-Agent: FakeSIP",
            *[f"{k}: {v}" for k, v in (extra or {}).items()],
            f"Content-Length: {len(body.encode())}",
            "",
            "",
        ])
        if self.transport:
            self.transport.sendto(head.encode() + body.encode(), addr)

    def _sdp(self, codec: str | None = None, port: int | None = None) -> str:
        codec = codec or self.codec
        pt, name = (0, "PCMU") if codec == "pcmu" else (8, "PCMA")
        return (
            "v=0\r\no=fakesip 1 1 IN IP4 127.0.0.1\r\ns=FakeSIP\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
            f"m=audio {port if port is not None else self.decoy.addr[1]} RTP/AVP {pt} 101\r\n"
            f"a=rtpmap:{pt} {name}/8000\r\na=rtpmap:101 telephone-event/8000\r\na=sendrecv\r\n"
        )

    # ---------- server side of each method ----------

    async def _on_register(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        if h.get("expires", "").strip() == "0":
            self._send_response(200, "OK", h, addr, extra={"Contact": f"<sip:{self.username}@127.0.0.1:{self.sip_port}>;expires=0"})
            self.events.append("unregistered")
            return
        if self.challenge_register and not self._auth_ok(h, "REGISTER", uri):
            self._send_response(407, "Proxy Authentication Required", h, addr, extra=self._challenge())
            self.events.append("register-challenged")
            return
        self._send_response(
            200, "OK", h, addr, received=True,
            extra={"Contact": f"<sip:{self.username}@127.0.0.1:{self.sip_port}>;expires=300"},
        )
        self.events.append("registered")

    async def _on_options(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        self._send_response(200, "OK", h, addr, extra={"Allow": "INVITE, ACK, BYE, CANCEL, OPTIONS"})

    async def _on_invite(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        cid = h.get("call-id", "")
        self.invite_branches.setdefault(cid, []).append(_branch_of(h.get("via", "")))
        existing = self.dialogs.get(cid)
        if existing is not None and existing["answered"]:
            # re-INVITE (session refresh): optionally challenge it, optionally move the media address
            if self.challenge_refresh and (self.challenge_refresh == "always" or not self._auth_ok(h, "INVITE", uri)):
                self._send_response(407, "Proxy Authentication Required", h, addr, extra=self._challenge())
                self.events.append("refresh-challenged")
                return
            sdp_port = existing["rtp_port"]
            if self.refresh_moves_rtp and not existing.get("moved"):
                existing["moved"] = True
                sdp_port = self.moved_media.addr[1]
                self.events.append("refresh-moved-media")
            self._send_response(
                200, "OK", h, addr, body=self._sdp(existing["codec"], sdp_port), to_tag=existing["to_tag"],
                extra={"Contact": f"<sip:peer@127.0.0.1:{self.sip_port}>", "Content-Type": "application/sdp",
                       "Session-Expires": f"{self.session_expires};refresher=uac"},
            )
            self.events.append("re-invite-answered")
            return
        if self.drop_invites > 0:
            self.drop_invites -= 1
            self.events.append("invite-dropped")
            return
        if self.challenge_invite and not self._auth_ok(h, "INVITE", uri):
            self._send_response(407, "Proxy Authentication Required", h, addr, extra=self._challenge())
            self.events.append("invite-challenged")
            return
        to_tag = "srvtag" + cid[-6:]
        dlg = {"h": dict(h), "addr": addr, "uri": uri, "to_tag": to_tag, "answered": False, "pending_answer": True, "codec": self.codec, "sdp": body}
        self.dialogs[cid] = dlg
        if self.invite_mode == "silent":
            self.events.append("invite-silent")  # not even a 100 Trying: the request goes into a black hole
            return
        self._send_response(100, "Trying", h, addr)
        contact = {"Contact": f"<sip:peer@127.0.0.1:{self.sip_port}>"}
        if self.invite_mode == "reject":
            self._send_response(self.reject_code, "Busy Here", h, addr, to_tag=to_tag)
            self.events.append("invite-rejected")
            return
        if self.invite_mode == "redirect":
            self._send_response(self.reject_code if 300 <= self.reject_code < 400 else 302, "Moved Temporarily", h, addr, to_tag=to_tag,
                                extra={"Contact": "<sip:10086@127.0.0.1:65000>"})
            self.events.append("invite-redirected")
            return
        if self.send_early_sdp:
            self._send_response(183, "Session Progress", h, addr, body=self._sdp(dlg["codec"]), to_tag=to_tag, extra={**contact, "Content-Type": "application/sdp"})
        else:
            self._send_response(180, "Ringing", h, addr, to_tag=to_tag)
        if self.invite_mode == "ring_forever":
            self.events.append("ringing-forever")
            return
        task = asyncio.create_task(self._answer_later(cid, dlg))
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def _answer_later(self, cid: str, dlg: dict[str, Any]) -> None:
        await asyncio.sleep(self.answer_delay)
        if not dlg.get("pending_answer", True) or cid not in self.dialogs:
            return
        dlg["pending_answer"] = False
        self.answer_call(cid)

    def answer_call(self, cid: str) -> None:
        """Send 200 OK for the agent's INVITE (also used to simulate a late answer after CANCEL)."""
        dlg = self.dialogs[cid]
        dlg["answered"] = True
        extra = {"Contact": f"<sip:peer@127.0.0.1:{self.sip_port}>", "Content-Type": "application/sdp",
                 "Session-Expires": f"{self.session_expires};refresher=uac"}
        if self.record_route:
            extra["Record-Route"] = f"<sip:127.0.0.1:{self.sip_port};lr>"
        elif self.record_route_strict:
            extra["Record-Route"] = f"<sip:127.0.0.1:{self.sip_port}>"
        sdp_port = None if self.sdp_from_decoy else self.rtp.addr[1]
        dlg["rtp_port"] = sdp_port if sdp_port is not None else self.decoy.addr[1]
        self._send_response(200, "OK", dlg["h"], dlg["addr"], body=self._sdp(dlg["codec"], sdp_port), to_tag=dlg["to_tag"], extra=extra)
        self.events.append("answered")
        if self.stream_speech_on_answer:
            self._spawn(self._stream_speech_later(dlg))
        if self.silence_after_answer > 0:
            self._spawn(self._stream_silence(self.silence_after_answer))
        if self.peer_bye_after > 0:
            self._spawn(self._peer_bye_later(cid, dlg))

    def _spawn(self, coro) -> None:
        task = asyncio.create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def _stream_silence(self, seconds: float) -> None:
        """A live phone keeps RTP flowing even when nobody speaks: one silent frame every 400 ms."""
        target = self.agent_rtp_addr()
        codec = self.codec
        pt = 0 if codec == "pcmu" else 8
        seq, ts = 0, 0
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline and self.rtp.transport:
            self.rtp.transport.sendto(struct.pack("!BBHII", 0x80, pt, seq, ts, 0x4321) + (b"\xff" if pt == 0 else b"\xd5") * 160, target)
            seq += 1
            ts += 3200
            await asyncio.sleep(0.4)

    async def _stream_speech_later(self, dlg: dict[str, Any]) -> None:
        await asyncio.sleep(0.6)
        await self.stream_speech()

    async def _peer_bye_later(self, cid: str, dlg: dict[str, Any]) -> None:
        await asyncio.sleep(self.peer_bye_after)
        self.send_bye(cid)

    async def _on_bye(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        if self.drop_bye:
            self.events.append("bye-dropped")
            return
        if self.challenge_bye and not self._auth_ok(h, "BYE", uri):
            self._send_response(407, "Proxy Authentication Required", h, addr, extra=self._challenge())
            self.events.append("bye-challenged")
            return
        self._send_response(200, "OK", h, addr)
        self.events.append("bye-ok")

    async def _on_cancel(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        cid = h.get("call-id", "")
        self._send_response(200, "OK", h, addr)
        dlg = self.dialogs.get(cid)
        if dlg is not None and not dlg["answered"]:
            dlg["pending_answer"] = False
            self._send_response(487, "Request Terminated", dlg["h"], dlg["addr"], to_tag=dlg["to_tag"])
            self.events.append("invite-487-sent")
        self.events.append("cancelled")

    async def _on_ack(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        cid = h.get("call-id", "")
        via_branch = _branch_of(h.get("via", ""))
        # A 2xx ACK is its own transaction (new branch); a non-2xx ACK stays inside the INVITE transaction
        in_invite_transaction = via_branch in self.invite_branches.get(cid, [])
        self.events.append("ack-non2xx" if in_invite_transaction else "ack-2xx")
        self.acks.append({"callId": cid, "uri": uri, "route": h.get("route", ""), "same_branch_as_invite": in_invite_transaction})

    async def _on_update(self, uri: str, h: dict[str, str], body: str, addr: tuple[str, int]) -> None:
        self._send_response(200, "OK", h, addr)

    # ---------- server-originated traffic ----------

    def agent_rtp_addr(self, cid: str | None = None) -> tuple[str, int] | None:
        """RTP address the agent advertised (in its INVITE offer, or in the 200 OK answer to our INVITE)."""
        if cid is None:
            candidates = [d for d in self.dialogs.values() if d["answered"]]
            sdp = candidates[-1]["sdp"] if candidates else ""
        elif cid in self.dialogs:
            sdp = self.dialogs[cid]["sdp"]
        else:
            sdp = self.server_dialogs.get(cid, {}).get("sdp", "")
        host = re.search(r"c=IN IP4 (\S+)", sdp or "")
        port = re.search(r"m=audio (\d+)", sdp or "")
        if not host or not port:
            return None
        return host.group(1), int(port.group(1))

    async def stream_speech(
        self,
        *,
        voiced_packets: int = 25,
        silent_packets: int = 50,
        from_decoy: bool = False,
        target: tuple[str, int] | None = None,
    ) -> None:
        """500 ms of a loud tone followed by 1 s of silence, 20 ms G.711 frames, from the server's real RTP socket."""
        transport = self.decoy.transport if from_decoy else self.rtp.transport
        if target is None:
            target = self.agent_rtp_addr()
        assert target is not None, "no answered call to stream audio into"
        answered = [d for d in self.dialogs.values() if d["answered"]]
        codec = answered[-1]["codec"] if answered else self.codec
        pt = 0 if codec == "pcmu" else 8
        tone = (6000 * np.sin(2 * np.pi * 350 * np.arange(160) / 8000.0)).astype("<i2").tobytes()
        silence = bytes(320)
        seq, ts = 0, 160 * 100
        for i in range(voiced_packets + silent_packets):
            pcm = tone if i < voiced_packets else silence
            payload = pcmu_encode(pcm) if codec == "pcmu" else pcma_encode(pcm)
            hdr = struct.pack("!BBHII", 0x80, (0x80 | pt) if i == 0 else pt, seq, ts, 0x1234)
            transport.sendto(hdr + payload, target)  # type: ignore[union-attr]
            seq += 1
            ts += 160
            await asyncio.sleep(0.02)

    def send_invite(self, agent_addr: tuple[str, int], *, to_user: str = "1001", from_user: str = "13800138000", sdp: bool = True) -> str:
        cid = f"srv-{len(self.requests)}-{int(time.time() * 1000)}"
        branch = "z9hG4bKsrv" + cid
        headers = {
            "Via": f"SIP/2.0/UDP 127.0.0.1:{self.sip_port};branch={branch};rport",
            "Max-Forwards": "70",
            "From": f"<sip:{from_user}@127.0.0.1>;tag=srvfrom{len(self.requests)}",
            "To": f"<sip:{to_user}@127.0.0.1>",
            "Call-ID": cid,
            "CSeq": "1 INVITE",
            "Contact": f"<sip:{from_user}@127.0.0.1:{self.sip_port}>",
        }
        body = ""
        if sdp:
            headers["Content-Type"] = "application/sdp"
            body = self._sdp(self.codec, self.rtp.addr[1])
        self.server_dialogs[cid] = {"h": dict(headers), "addr": agent_addr, "answered": False}
        if self.transport:
            self.transport.sendto(build_request("INVITE", f"sip:{to_user}@{agent_addr[0]}:{agent_addr[1]}", headers, body), agent_addr)
        return cid

    def send_cancel(self, cid: str) -> None:
        """The caller withdraws its INVITE: same branch / CSeq number / Call-ID as the INVITE."""
        sd = self.server_dialogs[cid]
        branch = re.search(r"branch=([^;>\s]+)", sd["h"]["Via"]).group(1)
        headers = {
            "Via": f"SIP/2.0/UDP 127.0.0.1:{self.sip_port};branch={branch};rport",
            "Max-Forwards": "70",
            "From": sd["h"]["From"],
            "To": sd["h"]["To"],
            "Call-ID": cid,
            "CSeq": "1 CANCEL",
        }
        if self.transport:
            self.transport.sendto(build_request("CANCEL", f"sip:{self.username}@{sd['addr'][0]}:{sd['addr'][1]}", headers), sd["addr"])

    def send_bye(self, cid: str) -> None:
        """Server hangs up: for agent-originated calls it is the UAS sending BYE, for its own calls the UAC."""
        n = len(self.requests)
        if cid in self.dialogs:
            dlg = self.dialogs[cid]
            orig = dlg["h"]
            addr = dlg["addr"]
            headers = {
                "Via": f"SIP/2.0/UDP 127.0.0.1:{self.sip_port};branch=z9hG4bKbye{n};rport",
                "Max-Forwards": "70",
                "From": f"{orig['to']};tag={dlg['to_tag']}",
                "To": orig["from"],
                "Call-ID": cid,
                "CSeq": "2 BYE",
            }
        else:
            sd = self.server_dialogs[cid]
            addr = sd["addr"]
            headers = {
                "Via": f"SIP/2.0/UDP 127.0.0.1:{self.sip_port};branch=z9hG4bKbye{n};rport",
                "Max-Forwards": "70",
                "From": sd["h"]["From"],
                "To": sd.get("agent_to") or sd["h"]["To"],
                "Call-ID": cid,
                "CSeq": "2 BYE",
            }
        target = f"sip:{self.username}@{addr[0]}:{addr[1]}"
        if self.transport:
            self.transport.sendto(build_request("BYE", target, headers), addr)

    def send_ack_for(self, cid: str) -> None:
        """ACK the agent's 200 OK to a server-originated INVITE."""
        sd = self.server_dialogs[cid]
        addr = sd["addr"]
        headers = {
            "Via": f"SIP/2.0/UDP 127.0.0.1:{self.sip_port};branch=z9hG4bKack{len(self.requests)};rport",
            "Max-Forwards": "70",
            "From": sd["h"]["From"],
            "To": sd.get("agent_to") or sd["h"]["To"],
            "Call-ID": cid,
            "CSeq": "1 ACK",
        }
        if self.transport:
            self.transport.sendto(build_request("ACK", f"sip:peer@{addr[0]}:{addr[1]}", headers), addr)


def _branch_of(via: str) -> str:
    m = re.search(r"branch=([^;>\s]+)", (via or "").split("\r\n")[0])
    return m.group(1) if m else ""
