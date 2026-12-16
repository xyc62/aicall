"""Real-time live call executor for AICall voice-runtime.

Connects outbound call dispatch from Java Control Plane to the 7-Guard Anti-Jump DialogueEngine,
pushing call.answered / call.turn / call.ended callbacks back to Java for WebSocket broadcast & DB persistence.
Supports real-time monitor, human handover (AI mute), agent_say, customer_say, and hangup.
"""
from __future__ import annotations

import asyncio
import contextlib
import logging
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

from .dialogue_engine import DialogueEngine
from .media_engines import BgeSemanticClient, LlmFallbackClient, synthesize_pcm16
from .media_gateway import CallAudioRecorder
from .state import RuntimeState

log = logging.getLogger("aicall.call_executor")

CallbackFn = Callable[[dict[str, Any]], Awaitable[None]]

DEFAULT_AUTO_TURNS = [
    "你们学费多少钱？",
    "是的，孩子今年高三，可以了解一下",
    "好的，可以加这个手机号的微信发资料",
]


@dataclass
class LiveCallSession:
    call_uuid: str
    tenant_id: str
    script_id: str
    dialogue_session_id: str
    phone: str
    customer_name: str
    auto_customer: bool = False
    monitoring: bool = False
    handover: bool = False
    ended: bool = False
    auto_turn_idx: int = 0
    last_activity_at: float = field(default_factory=time.monotonic)
    voice_code: str = ""
    external_call_id: str = ""
    external_aliases: set[str] = field(default_factory=set)
    real_media: bool = False
    answered_notified: bool = False
    opening_pcm: bytes = b""
    opening_msgs: list[dict[str, Any]] = field(default_factory=list)
    entry_trace: dict[str, Any] = field(default_factory=dict)
    init_turn_epoch: int = 1
    init_grade: str = "C类(很少)"
    opening_ready: asyncio.Event = field(default_factory=asyncio.Event)
    recorder: CallAudioRecorder | None = None
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    bg_task: asyncio.Task | None = None


class LiveCallExecutor:
    def __init__(
        self,
        state: RuntimeState,
        engine: DialogueEngine,
        notify: CallbackFn,
        *,
        bge_client: BgeSemanticClient | None = None,
        llm_client: LlmFallbackClient | None = None,
        http_client_getter: Callable[[], Any] | None = None,
    ) -> None:
        self._state = state
        self._engine = engine
        self._notify = notify
        self._bge_client = bge_client
        self._llm_client = llm_client
        self._http_client_getter = http_client_getter
        self._calls: dict[str, LiveCallSession] = {}
        self._ext_alias: dict[str, str] = {}

    def resolve_call_uuid(self, raw_id: str) -> str:
        s = (raw_id or "").strip()
        if not s:
            return ""
        if s in self._calls:
            return s
        return self._ext_alias.get(s, s)

    def has_call(self, call_uuid: str) -> bool:
        return call_uuid in self._calls

    def bind_external_alias(self, call_uuid: str, external_call_id: str) -> bool:
        s = self._calls.get(call_uuid)
        ext = (external_call_id or "").strip()
        if not s or s.ended or not ext:
            return False
        s.external_call_id = ext
        s.external_aliases.add(ext)
        if ext != call_uuid:
            self._ext_alias[ext] = call_uuid
        if call_uuid in self._state.active_calls:
            self._state.active_calls[call_uuid]["externalCallId"] = ext
        return True

    def is_first_media_connect(self, call_uuid: str) -> bool:
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if not s or s.ended:
            return False
        return not s.answered_notified

    def get_opening_pcm(self, call_uuid: str) -> bytes:
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        return s.opening_pcm if s else b""

    async def wait_opening_pcm(self, call_uuid: str, timeout: float = 2.0) -> bytes:
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if not s:
            return b""
        if not s.opening_ready.is_set():
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(s.opening_ready.wait(), timeout=timeout)
        return s.opening_pcm if not s.ended else b""

    async def mark_media_connected(self, call_uuid: str) -> bool:
        """Emit call.answered + opening call.turn when real WS media connects. Returns True on first connect."""
        resolved = self.resolve_call_uuid(call_uuid)
        s = self._calls.get(resolved)
        if not s or s.ended or s.answered_notified:
            return False
        async with s.lock:
            if s.ended or s.answered_notified:
                return False
            s.answered_notified = True
            s.last_activity_at = time.monotonic()
            if resolved in self._state.active_calls:
                self._state.active_calls[resolved]["status"] = "talking"
        await self._emit_answered_and_opening(s)
        return True

    async def _emit_answered_and_opening(self, session: LiveCallSession) -> None:
        entry_trace = session.entry_trace or {}
        await self._notify({
            "eventId": uuid.uuid4().hex,
            "type": "call.answered",
            "callUuid": session.call_uuid,
            "nodeName": entry_trace.get("toNodeName", "开场白"),
        })
        for m in session.opening_msgs:
            if session.ended:
                break
            await self._notify({
                "eventId": uuid.uuid4().hex,
                "type": "call.turn",
                "callUuid": session.call_uuid,
                "role": "ai",
                "text": m.get("text", ""),
                "nodeId": entry_trace.get("toNodeId"),
                "nodeName": m.get("nodeName", "开场白"),
                "turnEpoch": session.init_turn_epoch,
                "grade": session.init_grade,
                "decisionTrace": entry_trace,
            })

    def append_uplink_pcm(self, call_uuid: str, pcm_bytes: bytes) -> None:
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if s and not s.ended and s.recorder:
            s.recorder.append_mono_stream("customer", pcm_bytes)

    def start_call(
        self,
        *,
        call_uuid: str,
        tenant_id: str,
        script_id: str,
        graph: dict[str, Any],
        phone: str,
        customer_name: str,
        variables: dict[str, Any] | None = None,
        auto_customer: bool = False,
        voice_code: str = "",
        external_call_id: str = "",
        real_media: bool = False,
        spawn_fn: Callable[[Awaitable[Any]], asyncio.Task],
    ) -> dict[str, Any]:
        # Start real 7-Guard DialogueEngine session (pinned=True so simulation traffic never evicts live calls)
        init_res = self._engine.start_session(graph, variables or {}, tenant_id=tenant_id, pinned=True)
        ext_id = (external_call_id or "").strip()
        session = LiveCallSession(
            call_uuid=call_uuid,
            tenant_id=tenant_id,
            script_id=script_id,
            dialogue_session_id=init_res["sessionId"],
            phone=phone,
            customer_name=customer_name,
            auto_customer=False if real_media else auto_customer,
            voice_code=voice_code,
            external_call_id=ext_id,
            real_media=real_media,
            opening_msgs=list(init_res.get("messages") or []),
            entry_trace=dict(init_res.get("decisionTrace") or {}),
            init_turn_epoch=int(init_res.get("turnEpoch") or 1),
            init_grade=str(init_res.get("grade") or "C类(很少)"),
            recorder=CallAudioRecorder(call_uuid),
        )
        self._calls[call_uuid] = session
        if ext_id:
            session.external_aliases.add(ext_id)
            if ext_id != call_uuid:
                self._ext_alias[ext_id] = call_uuid
        self._state.active_calls[call_uuid] = {
            "callUuid": call_uuid,
            "externalCallId": ext_id,
            "phone": phone,
            "scriptId": script_id,
            "status": "ringing",
            "realMedia": real_media,
        }

        async def _lifecycle() -> None:
            try:
                http_client = self._http_client_getter() if self._http_client_getter else None
                tts_cfg = self._state.configs.get("tts") or {}
                asr_cfg = self._state.configs.get("asr") or {}
                opening_msgs = session.opening_msgs

                async def _pre_synth_opening() -> bytes:
                    buf = bytearray()
                    for m in opening_msgs:
                        m_text = m.get("text", "")
                        pcm = await synthesize_pcm16(
                            m_text, tts_cfg, voice_code=session.voice_code, http_client=http_client, asr_cfg=asr_cfg
                        )
                        if pcm:
                            buf.extend(pcm)
                    return bytes(buf)

                # Real WS media mode: pre-synthesize greeting immediately and wait for Chitu audiows to connect
                if session.real_media:
                    opening_pcm = await _pre_synth_opening()
                    if not session.ended and opening_pcm:
                        session.opening_pcm = opening_pcm
                        if session.recorder:
                            session.recorder.append_mono_turn("ai", opening_pcm)
                    session.opening_ready.set()
                    return

                # Sim mode: pre-synthesize opening PCM concurrently with 0.5s simulated ring delay
                synth_task = asyncio.create_task(_pre_synth_opening())
                await asyncio.sleep(0.5)
                if session.ended:
                    synth_task.cancel()
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await synth_task
                    return
                opening_pcm = await synth_task
                if session.ended:
                    return
                if opening_pcm:
                    session.opening_pcm = opening_pcm
                    if session.recorder:
                        session.recorder.append_mono_turn("ai", opening_pcm)
                session.opening_ready.set()

                async with session.lock:
                    if session.ended or session.answered_notified:
                        return
                    session.answered_notified = True
                    self._state.active_calls[call_uuid]["status"] = "talking"
                await self._emit_answered_and_opening(session)

                if not session.auto_customer:
                    return

                # Drive realistic auto-customer turns while respecting Human Handover mute & Hangup
                while not session.ended and session.auto_turn_idx < len(DEFAULT_AUTO_TURNS):
                    await asyncio.sleep(4.2)
                    if session.ended:
                        return
                    if session.handover:
                        continue
                    utterance = DEFAULT_AUTO_TURNS[session.auto_turn_idx]
                    session.auto_turn_idx += 1
                    await self._process_customer_turn(session, utterance)

                # Ensure auto-customer calls always terminate cleanly if script did not hit a hangup node
                while not session.ended and session.handover:
                    await asyncio.sleep(2.0)
                if not session.ended:
                    audio_path = await self._cleanup_call(session)
                    await self._notify({
                        "eventId": uuid.uuid4().hex,
                        "type": "call.ended",
                        "callUuid": call_uuid,
                        "endReason": "多轮对话完成挂机",
                        "audioPath": audio_path,
                    })
            except asyncio.CancelledError:
                return
            except Exception as exc:  # noqa: BLE001
                log.warning("Live call lifecycle error for %s: %s", call_uuid, exc)
                if not session.ended:
                    audio_path = await self._cleanup_call(session)
                    with contextlib.suppress(Exception):
                        await self._notify({
                            "eventId": uuid.uuid4().hex,
                            "type": "call.ended",
                            "callUuid": call_uuid,
                            "endReason": "执行异常挂机",
                            "audioPath": audio_path,
                        })
            finally:
                session.opening_ready.set()

        session.bg_task = spawn_fn(_lifecycle())
        return {
            "accepted": True,
            "callUuid": call_uuid,
            "dialogueSessionId": session.dialogue_session_id,
        }

    async def control_call(
        self,
        call_uuid: str,
        action: str,
        text: str = "",
        *,
        record_customer_tts: bool = True,
        notify_ended: bool = False,
        end_reason: str = "通话挂断",
        ai_speaking: bool = False,
        playback_progress_pct: int = 100,
    ) -> dict[str, Any]:
        resolved = self.resolve_call_uuid(call_uuid)
        session = self._calls.get(resolved)
        if session is None:
            raise KeyError(f"活跃通话不存在: {call_uuid}")

        act = (action or "").strip().lower()
        session.last_activity_at = time.monotonic()
        if act == "monitor":
            session.monitoring = True
            return {"ok": True, "callUuid": call_uuid, "monitoring": True}
        if act == "unmonitor":
            session.monitoring = False
            return {"ok": True, "callUuid": call_uuid, "monitoring": False}
        if act == "handover":
            session.handover = True
            session.monitoring = False
            return {"ok": True, "callUuid": call_uuid, "handover": True}
        if act == "resume_ai":
            session.handover = False
            return {"ok": True, "callUuid": call_uuid, "handover": False}
        if act == "agent_say":
            if session.ended or not session.handover:
                raise ValueError("仅在人工接管通话中支持发送人工回复")
            if session.recorder and text.strip():
                http_client = self._http_client_getter() if self._http_client_getter else None
                agent_pcm = await synthesize_pcm16(
                    text.strip(),
                    self._state.configs.get("tts") or {},
                    http_client=http_client,
                    asr_cfg=self._state.configs.get("asr") or {},
                )
                async with session.lock:
                    if not session.ended and session.recorder:
                        session.recorder.append_mono_turn("agent", agent_pcm)
            return {"ok": True, "callUuid": call_uuid, "handover": True, "spoken": text}
        if act == "customer_say":
            clean = (text or "").strip()
            if not clean:
                idx = min(session.auto_turn_idx, len(DEFAULT_AUTO_TURNS) - 1)
                clean = DEFAULT_AUTO_TURNS[idx]
                session.auto_turn_idx = min(session.auto_turn_idx + 1, len(DEFAULT_AUTO_TURNS))
            return await self._process_customer_turn(
                session,
                clean,
                record_customer_tts=record_customer_tts,
                ai_speaking=ai_speaking,
                playback_progress_pct=playback_progress_pct,
            )
        if act == "hangup":
            audio_path = await self._cleanup_call(session)
            if notify_ended:
                with contextlib.suppress(Exception):
                    await self._notify({
                        "eventId": uuid.uuid4().hex,
                        "type": "call.ended",
                        "callUuid": call_uuid,
                        "endReason": end_reason,
                        "audioPath": audio_path,
                    })
            return {"ok": True, "callUuid": call_uuid, "ended": True, "audioPath": audio_path}
        raise ValueError(f"不支持的控制指令: {action}")

    async def reap_stale_sessions(self, max_idle_sec: float = 900.0) -> int:
        now = time.monotonic()
        reaped = 0
        for session in list(self._calls.values()):
            if not session.ended and (now - session.last_activity_at) > max_idle_sec:
                log.warning("Reaping idle voice-runtime call session %s", session.call_uuid)
                audio_path = await self._cleanup_call(session)
                with contextlib.suppress(Exception):
                    await self._notify({
                        "eventId": uuid.uuid4().hex,
                        "type": "call.ended",
                        "callUuid": session.call_uuid,
                        "endReason": "空闲超时自动挂断",
                        "audioPath": audio_path,
                    })
                reaped += 1
        return reaped

    async def _process_customer_turn(
        self,
        session: LiveCallSession,
        user_text: str,
        *,
        record_customer_tts: bool = True,
        ai_speaking: bool = False,
        playback_progress_pct: int = 100,
    ) -> dict[str, Any]:
        async with session.lock:
            if session.ended:
                return {"ok": False, "ended": True}
            session.last_activity_at = time.monotonic()
            http_client = self._http_client_getter() if self._http_client_getter else None
            tts_cfg = self._state.configs.get("tts") or {}
            asr_cfg = self._state.configs.get("asr") or {}

            if record_customer_tts and session.recorder and user_text.strip():
                cust_pcm = await synthesize_pcm16(user_text.strip(), {}, http_client=None)
                session.recorder.append_mono_turn("customer", cust_pcm)

            await self._notify({
                "eventId": uuid.uuid4().hex,
                "type": "call.turn",
                "callUuid": session.call_uuid,
                "role": "customer",
                "text": user_text,
                "nodeName": "客户语音识别",
            })
            if session.ended:
                return {"ok": False, "ended": True}

            # Human takeover mutes AI engine completely!
            if session.handover:
                return {"ok": True, "mutedByHandover": True, "callUuid": session.call_uuid}

            res = await self._engine.step_session(
                session.dialogue_session_id,
                user_text,
                tenant_id=session.tenant_id,
                script_id=session.script_id,
                shield_rules=self._state.shield_rules,
                ai_speaking=ai_speaking,
                playback_progress_pct=playback_progress_pct,
                engine_configs=self._state.configs,
                bge_client=self._bge_client,
                llm_client=self._llm_client,
                http_client=http_client,
            )
            if session.ended:
                return {"ok": False, "ended": True}
            session.last_activity_at = time.monotonic()
            trace = res.get("decisionTrace") or {}
            tag = ""
            if trace.get("matchedBy") in ("KB", "KB_HIGH", "BGE_KB"):
                tag = f"命中知识库：{trace.get('matchedRule', '')}"
            elif trace.get("matchedBy") == "SHIELD":
                tag = f"天盾拦截：{trace.get('matchedRule', '')}"
            elif trace.get("matchedBy") == "LLM_FALLBACK":
                tag = f"受控大模型：{trace.get('matchedRule', '')}"
            elif trace.get("matchedRule"):
                tag = f"命中：{trace.get('matchedRule', '')}"

            reply_pcm_buf = bytearray()
            for m in res.get("messages") or []:
                if session.ended:
                    break
                m_text = m.get("text", "")
                ai_pcm = await synthesize_pcm16(
                    m_text, tts_cfg, voice_code=session.voice_code, http_client=http_client, asr_cfg=asr_cfg
                )
                if session.ended:
                    break
                if ai_pcm:
                    reply_pcm_buf.extend(ai_pcm)
                    if session.recorder:
                        session.recorder.append_mono_turn("ai", ai_pcm)
                await self._notify({
                    "eventId": uuid.uuid4().hex,
                    "type": "call.turn",
                    "callUuid": session.call_uuid,
                    "role": "ai",
                    "text": m_text,
                    "nodeId": trace.get("toNodeId"),
                    "nodeName": m.get("nodeName", "AI 语音助手"),
                    "turnEpoch": res.get("turnEpoch", 1),
                    "grade": res.get("grade", ""),
                    "isLlm": bool(m.get("isLlm") or trace.get("isLlm")),
                    "tag": tag,
                    "decisionTrace": trace,
                })

            if res.get("callEnded"):
                end_reason = res.get("endReason") or "流程结束挂机"
                # Keep active WS stream open briefly so media_gateway can finish sending goodbye playAudio + hangup
                audio_path = await self._cleanup_call(session, close_media_stream=False)
                await self._notify({
                    "eventId": uuid.uuid4().hex,
                    "type": "call.ended",
                    "callUuid": session.call_uuid,
                    "endReason": end_reason,
                    "grade": res.get("grade", ""),
                    "audioPath": audio_path,
                    "goodbyeDurationMs": len(reply_pcm_buf) // 16,
                })

            out = {"ok": True, "callUuid": session.call_uuid, "engineResult": res}
            if reply_pcm_buf:
                out["_replyPcm"] = bytes(reply_pcm_buf)
            return out

    async def _cleanup_call(self, session: LiveCallSession, *, close_media_stream: bool = True) -> str:
        session.ended = True
        audio_path = ""
        if session.recorder is not None:
            with contextlib.suppress(Exception):
                audio_path = session.recorder.finalize()
        if session.bg_task and not session.bg_task.done():
            current = asyncio.current_task()
            if session.bg_task is not current:
                session.bg_task.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await session.bg_task
        self._calls.pop(session.call_uuid, None)
        all_aliases = set(session.external_aliases)
        if session.external_call_id:
            all_aliases.add(session.external_call_id)
        for alias in all_aliases:
            if self._ext_alias.get(alias) == session.call_uuid:
                self._ext_alias.pop(alias, None)
        self._state.active_calls.pop(session.call_uuid, None)
        self._engine._sessions.pop(session.dialogue_session_id, None)

        # Record ended IDs for WS storm guard; wake up attached WS stream on external hangup/reap
        ended_ids = getattr(self._state, "_ws_ended_ids", None)
        if isinstance(ended_ids, dict):
            now_m = time.monotonic()
            ended_ids[session.call_uuid] = now_m
            for alias in all_aliases:
                ended_ids[alias] = now_m
        if close_media_stream:
            stream_entry = self._state.active_media_streams.get(session.call_uuid)
            if isinstance(stream_entry, dict):
                ev = stream_entry.get("_stop_event")
                if ev is not None:
                    ev.set()
        return audio_path
