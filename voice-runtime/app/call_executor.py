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
from .media_engines import (
    PCM_RATE,
    BgeSemanticClient,
    LlmFallbackClient,
    synthesize_pcm16,
    tts_engine_status,
    wav_bytes_to_pcm16,
)
from .media_gateway import CallAudioRecorder, get_script_audio_file
from .state import RuntimeState

log = logging.getLogger("aicall.call_executor")

CallbackFn = Callable[[dict[str, Any]], Awaitable[None]]

DEFAULT_AUTO_TURNS = [
    "你们学费多少钱？",
    "是的，孩子今年高三，可以了解一下",
    "好的，可以加这个手机号的微信发资料",
]

_PRESET_PCM_CACHE: dict[tuple[str, str], tuple[float, bytes]] = {}


def load_preset_speech(script_id: str, item_key: str) -> bytes:
    """A node's or knowledge item's pre-recorded audio as 8 kHz s16le mono PCM; empty when there is none."""
    try:
        found = get_script_audio_file(script_id, item_key)
    except Exception:  # noqa: BLE001  (unsafe key: nothing to play)
        return b""
    if not found:
        return b""
    path, _mime = found
    try:
        mtime = path.stat().st_mtime
        cached = _PRESET_PCM_CACHE.get((script_id, item_key))
        if cached is not None and cached[0] == mtime:
            return cached[1]
        pcm = wav_bytes_to_pcm16(path.read_bytes(), PCM_RATE)
    except Exception as exc:  # noqa: BLE001
        log.warning("Pre-recorded audio %s/%s is unreadable (%s)", script_id, item_key, exc.__class__.__name__)
        return b""
    _PRESET_PCM_CACHE[(script_id, item_key)] = (mtime, pcm)
    return pcm


def speech_gaps(graph: dict[str, Any], script_id: str) -> list[str]:
    """Names of the script's fixed lines that have no pre-recorded audio to play them with."""
    gaps: list[str] = []
    nodes = graph.get("nodes") or {}
    for node in (nodes.values() if isinstance(nodes, dict) else nodes):
        if str((node or {}).get("aiword") or "").strip() and not load_preset_speech(script_id, f"flow_{node.get('id')}"):
            gaps.append(str(node.get("name") or node.get("id") or ""))
    for kb in graph.get("knowledge") or graph.get("knowledgeBase") or []:
        voices = (kb or {}).get("voices") or []
        if str(((voices[0] if voices else {}) or {}).get("text") or "").strip() and not load_preset_speech(script_id, f"kb_{kb.get('id')}"):
            gaps.append(str(kb.get("title") or kb.get("id") or ""))
    return gaps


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
    preset_turns: int = 0   # AI lines played from the script's pre-recorded audio
    synth_turns: int = 0    # AI lines spoken by a speech engine
    # Call guards (real media only): driven by _guard_loop, a 1 s heartbeat that does not depend on RTP
    answered_at: float = 0.0                  # line answered; the max-call clock starts here
    last_customer_speech_at: float = 0.0      # the quiet clock restarts whenever the customer is heard
    ai_speaking_until: float = 0.0            # our own speech is still on the line until this moment
    last_preset_key: str = ""                 # last flow line the customer heard; replayed when nothing else can be said
    silence_prompt_count: int = 0
    last_silence_prompt_at: float = 0.0
    silence_exceeded: bool = False
    max_call_seconds: float = 0.0             # 0 = unlimited
    guard_task: asyncio.Task | None = None
    media: dict[str, Any] = field(default_factory=dict)   # speak / hangup / busy hooks of the real media path
    guard_line: bool = False   # the line on the air is a guard line (a silence prompt): the customer may always cut it
    customer_turn_start_ms: int | None = None   # recording offset of the first uplink frame of the customer turn being heard
    customer_turn_end_ms: int | None = None     # recording offset after the last uplink frame of that turn


def _apply_audio_span(payload: dict[str, Any], span: tuple[int, int] | None) -> None:
    """Attach a turn's ``audioStartMs`` / ``audioEndMs`` (offsets in the stereo recording) when it has audio."""
    if span and span[1] > span[0]:
        payload["audioStartMs"] = span[0]
        payload["audioEndMs"] = span[1]


def _span_of(start_ms: Any, end_ms: Any) -> tuple[int, int] | None:
    """A ``(start, end)`` pair stored as two fields, as a span when both ends are known."""
    if isinstance(start_ms, int) and isinstance(end_ms, int) and end_ms > start_ms:
        return (start_ms, end_ms)
    return None


# Defaults follow aisip guards.silence_* and fallback.user_no_feedback; override with configs["guards"]
GUARD_DEFAULTS: dict[str, Any] = {
    "silencePromptSeconds": 12.0,
    "silenceHangupSeconds": 30.0,
    "silencePrompts": ["您好，在吗", "喂，在听吗"],
    "silenceRetries": 3,
    "silenceExceedText": "那就不打扰您了，祝您生活愉快，再见。",
}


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

    def bind_external_alias(self, call_uuid: str, external_call_id: str, *, prefer_primary: bool = False) -> bool:
        s = self._calls.get(call_uuid)
        ext = (external_call_id or "").strip()
        if not s or s.ended or not ext:
            return False
        if not s.external_call_id or prefer_primary:
            prev = (s.external_call_id or "").strip()
            if prev and prev != ext:
                s.external_aliases.add(prev)
                if prev != call_uuid:
                    self._ext_alias[prev] = call_uuid
            s.external_call_id = ext
            if call_uuid in self._state.active_calls:
                self._state.active_calls[call_uuid]["externalCallId"] = ext
        s.external_aliases.add(ext)
        if ext != call_uuid:
            self._ext_alias[ext] = call_uuid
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

    async def mark_media_connected(
        self,
        call_uuid: str,
        *,
        speak: Callable[[bytes], Any] | None = None,
        hangup: Callable[..., Any] | None = None,
        busy: Callable[[], bool] | None = None,
    ) -> bool:
        """Emit call.answered + opening call.turn when real media connects. Returns True on first connect.

        speak / hangup / busy are the media path's hooks for the call guards: put PCM on the line,
        end the call (hangup(reason, drain=True) lets queued audio play out first) and report
        whether a customer utterance or an AI turn is in flight.
        """
        resolved = self.resolve_call_uuid(call_uuid)
        s = self._calls.get(resolved)
        if not s or s.ended:
            return False
        if speak is not None:
            s.media["speak"] = speak
        if hangup is not None:
            s.media["hangup"] = hangup
        if busy is not None:
            s.media["busy"] = busy
        if s.answered_notified:
            return False
        async with s.lock:
            if s.ended or s.answered_notified:
                return False
            s.answered_notified = True
            s.last_activity_at = time.monotonic()
            s.answered_at = s.last_activity_at
            s.last_customer_speech_at = s.answered_at
            if resolved in self._state.active_calls:
                self._state.active_calls[resolved]["status"] = "talking"
        if s.opening_pcm:
            self._note_ai_speech(s, s.opening_pcm)
        await self._emit_answered_and_opening(s)
        self._start_guard(s)
        return True

    @staticmethod
    def _note_ai_speech(session: LiveCallSession, pcm: bytes) -> None:
        if pcm:
            session.ai_speaking_until = max(session.ai_speaking_until, time.monotonic() + len(pcm) / (PCM_RATE * 2) + 0.5)

    def _guard_cfg(self) -> dict[str, Any]:
        return {**GUARD_DEFAULTS, **(self._state.configs.get("guards") or {})}

    @staticmethod
    def _guard_num(cfg: dict[str, Any], key: str) -> float:
        """A guard setting as a number; an unparsable value falls back to the default instead of killing the heartbeat."""
        try:
            return float(cfg.get(key) or 0)
        except (TypeError, ValueError):
            return float(GUARD_DEFAULTS[key])

    def _start_guard(self, session: LiveCallSession) -> None:
        # Guards only run where they can be heard: a media path that registered no way to speak (a pure WS line)
        # keeps its previous behaviour instead of logging prompts the customer never hears
        if not session.real_media or session.ended or not session.media.get("speak"):
            return
        if session.guard_task and not session.guard_task.done():
            return
        session.guard_task = asyncio.create_task(self._guard_loop(session))

    async def _guard_loop(self, session: LiveCallSession) -> None:
        """1 s heartbeat for the call guards: they must keep working when the peer stops sending RTP."""
        try:
            while not session.ended:
                await asyncio.sleep(1.0)
                if session.ended:
                    return
                try:
                    await self._guard_tick(session)
                except asyncio.CancelledError:
                    raise
                except Exception as exc:  # noqa: BLE001
                    log.warning("Guard tick on call %s failed: %s", session.call_uuid, exc)  # the next beat goes on
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001
            log.warning("Guard loop on call %s stopped: %s", session.call_uuid, exc)

    async def _guard_tick(self, session: LiveCallSession) -> None:
        if session.handover or not session.answered_at:
            return
        cfg = self._guard_cfg()
        action: tuple[str, Any] | None = None
        async with session.lock:
            if session.ended or session.handover:
                return
            now = time.monotonic()
            if session.max_call_seconds and now - session.answered_at >= session.max_call_seconds:
                action = ("max_call", f"超过最长通话时长 {int(session.max_call_seconds // 60)} 分钟，自动结束")
            else:
                busy = session.media.get("busy")
                # How long the customer has been quiet; our own playback does not count as their silence (aisip's measure)
                quiet = now - max(session.last_customer_speech_at, session.ai_speaking_until)
                hangup_s = self._guard_num(cfg, "silenceHangupSeconds")
                if hangup_s and quiet >= hangup_s and not session.silence_exceeded and not (busy and busy()):
                    session.silence_exceeded = True
                    action = ("silence_hangup", (f"客户静默 {int(quiet)} 秒，播放收尾话术后挂机", str(cfg.get("silenceExceedText") or "").strip()))
                else:
                    prompt_s = self._guard_num(cfg, "silencePromptSeconds")
                    if (prompt_s and not session.silence_exceeded and quiet >= prompt_s
                            and now - session.last_silence_prompt_at >= prompt_s and not (busy and busy())):
                        session.last_silence_prompt_at = now
                        action = ("silence_prompt", quiet)
        if action is None:
            return
        kind, payload = action
        if kind == "max_call":
            await self._guard_hangup(session, payload, "")
        elif kind == "silence_hangup":
            reason, farewell = payload
            await self._guard_hangup(session, reason, farewell)
        elif kind == "silence_prompt":
            await self._guard_prompt(session, cfg, payload)

    async def _guard_prompt(self, session: LiveCallSession, cfg: dict[str, Any], quiet: float) -> None:
        """Silence prompt: synthesize TTS outside session.lock so customer turns are never stalled."""
        prompts = [str(p).strip() for p in (cfg.get("silencePrompts") or []) if str(p).strip()]
        if not prompts:
            return
        retries = int(self._guard_num(cfg, "silenceRetries"))
        async with session.lock:
            if session.ended or session.handover:
                return
            if session.silence_prompt_count >= retries:
                session.silence_exceeded = True
                exceed_reason = f"客户静默 {int(quiet)} 秒，提醒 {session.silence_prompt_count} 次无应答，播放收尾话术后挂机"
                exceed_text = str(cfg.get("silenceExceedText") or "").strip()
            else:
                exceed_reason = ""
                exceed_text = ""
                index = session.silence_prompt_count % len(prompts)
                prompt_text = prompts[index]
                fallback_key = session.last_preset_key
        span: tuple[int, int] | None = None
        if exceed_reason:
            await self._guard_hangup(session, exceed_reason, exceed_text)
            return
        pcm = await self._speech_for(session, {
            "text": prompt_text,
            "presetKey": f"fb_silence_{index}",
            "fallbackKey": fallback_key,
            "nodeName": "静默提醒",
        }, None)
        async with session.lock:
            if session.ended or session.handover:
                return  # the call changed hands while the line was being prepared: it is not ours to speak into
            busy = session.media.get("busy")
            if busy and busy():
                return  # the customer started talking while the line was being prepared: do not queue behind their turn
            if not pcm:
                log.warning("Call %s: silence prompt %r cannot be voiced on this line", session.call_uuid, prompt_text)
                return  # not counted and not reported: the customer was told nothing, the hang-up clocks keep running
            session.silence_prompt_count += 1  # only prompts the customer could actually hear count
            log.info("Call %s: customer quiet for %.0fs, silence prompt #%d", session.call_uuid, quiet, session.silence_prompt_count)
            span = self._say_on_line(session, pcm)
        payload = {
            "eventId": uuid.uuid4().hex,
            "type": "call.turn",
            "callUuid": session.call_uuid,
            "role": "ai",
            "text": prompt_text,
            "nodeName": "静默提醒",
            "tag": "静默提醒",
        }
        _apply_audio_span(payload, span)
        await self._notify(payload)

    def _say_on_line(self, session: LiveCallSession, pcm: bytes) -> tuple[int, int] | None:
        """Put a guard line on the real line and into the recording. The caller holds the session lock.

        Returns the line's ``(start_ms, end_ms)`` in the recording, or ``None`` when it was not recorded.
        """
        session.guard_line = True
        span = None
        if session.recorder:
            span = session.recorder.append_mono_turn("ai", pcm)
        self._note_ai_speech(session, pcm)
        speak = session.media.get("speak")
        if speak:
            with contextlib.suppress(Exception):
                speak(pcm)
        return span

    async def _guard_hangup(self, session: LiveCallSession, reason: str, farewell: str) -> None:
        log.info("Guard on call %s: %s", session.call_uuid, reason)
        pcm = b""
        span: tuple[int, int] | None = None
        if farewell:
            pcm = await self._speech_for(
                session, {"text": farewell, "presetKey": "fb_silence_exceed", "nodeName": "静默收尾"}, None
            )
        goodbye_ms = 0
        async with session.lock:
            if session.ended or session.handover:
                session.silence_exceeded = False  # handed over while the farewell was being prepared: the guards step back
                return
            if pcm:
                goodbye_ms = len(pcm) // 16
                span = self._say_on_line(session, pcm)
            hangup = session.media.get("hangup")
            if hangup is not None:
                # The media path ends the call itself once the farewell has played out
                with contextlib.suppress(Exception):
                    hangup(reason, drain=True)
            audio_path = await self._cleanup_call(session, close_media_stream=hangup is None)
        if pcm:
            payload = {
                "eventId": uuid.uuid4().hex,
                "type": "call.turn",
                "callUuid": session.call_uuid,
                "role": "ai",
                "text": farewell,
                "nodeName": "静默收尾",
                "tag": "静默收尾",
            }
            _apply_audio_span(payload, span)
            await self._notify(payload)
        await self._notify({
            "eventId": uuid.uuid4().hex,
            "type": "call.ended",
            "callUuid": session.call_uuid,
            "externalCallId": session.external_call_id,
            "endReason": reason,
            "audioPath": audio_path,
            "goodbyeDurationMs": goodbye_ms,
        })


    async def _emit_answered_and_opening(self, session: LiveCallSession) -> None:
        entry_trace = session.entry_trace or {}
        await self._notify({
            "eventId": uuid.uuid4().hex,
            "type": "call.answered",
            "callUuid": session.call_uuid,
            "externalCallId": session.external_call_id,
            "nodeName": entry_trace.get("toNodeName", "开场白"),
        })
        for m in session.opening_msgs:
            if session.ended:
                break
            payload = {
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
            }
            _apply_audio_span(payload, _span_of(m.get("audioStartMs"), m.get("audioEndMs")))
            await self._notify(payload)

    def note_customer_speech(self, call_uuid: str) -> None:
        """The customer's voice was really heard on the line: the silence guards start over."""
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if s and not s.ended:
            s.last_customer_speech_at = time.monotonic()
            s.silence_prompt_count = 0

    def interrupt_policy(self, call_uuid: str) -> tuple[bool, int]:
        """(may be cut at all, progress in percent from which on) for the line on the air, as the script sets it.

        A dialogue line follows the “允许打断 / 打断进度” of the script sentences it is made of (a jump chain takes
        the strictest of them). A guard line (a silence prompt) may always be cut, since the customer's answer to it
        is the whole point of playing it.
        """
        free = (True, 0)
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if not s or s.ended or s.guard_line:
            return free
        dialogue = self._engine._sessions.get(s.dialogue_session_id)
        if dialogue is None:
            return free
        allowed, needed_pct, _mode = self._engine.line_policy(dialogue)
        return allowed, needed_pct

    def append_uplink_pcm(self, call_uuid: str, pcm_bytes: bytes) -> tuple[int, int] | None:
        """Write an uplink frame into the customer track. Returns its ``(start_ms, end_ms)`` in the recording, or None."""
        span: tuple[int, int] | None = None
        s = self._calls.get(self.resolve_call_uuid(call_uuid))
        if s and not s.ended and s.recorder and pcm_bytes:
            span = s.recorder.append_mono_stream("customer", pcm_bytes)
            if span is not None:
                # Fallback span for callers that do not track the utterance themselves (the VAD-less media paths)
                if s.customer_turn_start_ms is None:
                    s.customer_turn_start_ms = span[0]
                s.customer_turn_end_ms = span[1]
        return span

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
        # A real person on the line must hear speech: without a speech engine every fixed line must be pre-recorded
        if real_media:
            available, why = tts_engine_status(
                self._state.configs.get("tts") or {}, self._state.configs.get("asr") or {}, voice_code
            )
            if not available:
                gaps = speech_gaps(graph, str(script_id))
                if gaps:
                    log.error("Refusing real-media call %s: no speech engine and %d unrecorded lines", call_uuid, len(gaps))
                    shown = "、".join(f"「{name}」" for name in gaps[:3])
                    return {
                        "accepted": False,
                        "detail": (
                            f"语音合成(TTS)不可用（{why}），且话术中有 {len(gaps)} 处发声内容没有预录音频：{shown}"
                            f"{'等' if len(gaps) > 3 else ''}。请在话术编辑里为它们合成预录音频，或在「系统管理 → AI引擎配置」补全 TTS 凭证"
                        ),
                    }
                log.info("Real-media call %s speaks from pre-recorded audio only (no speech engine configured)", call_uuid)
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
        if real_media:
            # The script's own max-call setting, in minutes; 0 or unparsable means no limit
            settings = graph.get("settings")
            if isinstance(settings, dict):
                with contextlib.suppress(TypeError, ValueError):
                    session.max_call_seconds = max(0.0, float(settings.get("maxCallMin") or 0)) * 60.0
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
                opening_msgs = session.opening_msgs

                async def _pre_synth_opening() -> bytes:
                    # Each line goes into the recording exactly once, here, and remembers its span in the recording
                    buf = bytearray()
                    for m in opening_msgs:
                        msg_pcm = await self._speech_for(session, m, http_client)
                        span = None
                        if msg_pcm:
                            buf.extend(msg_pcm)
                            if session.recorder:
                                span = session.recorder.append_mono_turn("ai", msg_pcm)
                        m["audioStartMs"] = span[0] if span else None
                        m["audioEndMs"] = span[1] if span else None
                    return bytes(buf)

                # Real WS media mode: pre-synthesize greeting immediately and wait for Chitu audiows to connect
                if session.real_media:
                    opening_pcm = await _pre_synth_opening()
                    if not session.ended and opening_pcm:
                        session.opening_pcm = opening_pcm
                    session.opening_ready.set()
                    if session.answered_notified:
                        self._note_ai_speech(session, opening_pcm)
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

    def current_turn_epoch(self, call_uuid: str) -> int | None:
        resolved = self.resolve_call_uuid(call_uuid)
        session = self._calls.get(resolved)
        if session is None or session.ended:
            return None
        return self._engine.get_turn_epoch(session.dialogue_session_id)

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
        client_epoch: int | None = None,
        utterance_id: str | None = None,
        audio_start_ms: int | None = None,
        audio_end_ms: int | None = None,
    ) -> dict[str, Any]:
        """``audio_start_ms`` / ``audio_end_ms``: the span of the customer's speech in the recording, when the
        media path (VAD) knows it better than the frame-arrival fallback."""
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
                    strict=session.real_media,
                )
                agent_span: tuple[int, int] | None = None
                async with session.lock:
                    if not session.ended and session.recorder:
                        agent_span = session.recorder.append_mono_turn("agent", agent_pcm)
                result = {"ok": True, "callUuid": call_uuid, "handover": True, "spoken": text}
                _apply_audio_span(result, agent_span)
                return result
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
                client_epoch=client_epoch,
                utterance_id=utterance_id,
                audio_span=_span_of(audio_start_ms, audio_end_ms),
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
        client_epoch: int | None = None,
        utterance_id: str | None = None,
        audio_span: tuple[int, int] | None = None,
    ) -> dict[str, Any]:
        async with session.lock:
            if session.ended:
                return {"ok": False, "ended": True}
            session.last_activity_at = time.monotonic()
            if user_text.strip():
                session.last_customer_speech_at = session.last_activity_at
                session.silence_prompt_count = 0
            http_client = self._http_client_getter() if self._http_client_getter else None

            cust_span: tuple[int, int] | None = None
            if record_customer_tts and session.recorder and user_text.strip():
                # Only feeds the customer track of the recording: a failing engine must never break the turn
                with contextlib.suppress(Exception):
                    cust_span = session.recorder.append_mono_turn(
                        "customer", await synthesize_pcm16(user_text.strip(), {}, http_client=None)
                    )
            else:
                # Real line: the customer's own voice is already in the recording, written by the uplink as it arrived
                cust_span = audio_span or _span_of(session.customer_turn_start_ms, session.customer_turn_end_ms)
                session.customer_turn_start_ms = None
                session.customer_turn_end_ms = None

            cust_payload = {
                "eventId": uuid.uuid4().hex,
                "type": "call.turn",
                "callUuid": session.call_uuid,
                "role": "customer",
                "text": user_text,
                "nodeName": "客户语音识别",
            }
            _apply_audio_span(cust_payload, cust_span)
            await self._notify(cust_payload)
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
                client_epoch=client_epoch,
                utterance_id=utterance_id,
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
                ai_pcm = await self._speech_for(session, m, http_client)
                if session.ended:
                    break
                ai_span: tuple[int, int] | None = None
                if ai_pcm:
                    reply_pcm_buf.extend(ai_pcm)
                    if session.recorder:
                        ai_span = session.recorder.append_mono_turn("ai", ai_pcm)
                ai_payload = {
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
                }
                _apply_audio_span(ai_payload, ai_span)
                await self._notify(ai_payload)

            if reply_pcm_buf:
                session.guard_line = False  # what goes on the air next is a dialogue line, bound by its node's policy
                self._note_ai_speech(session, bytes(reply_pcm_buf))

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

    async def _speech_for(self, session: LiveCallSession, msg: dict[str, Any], http_client) -> bytes:
        """Audio for one AI line: the pre-recorded file, else synthesized speech, else the line's fallback recording."""
        preset_key = str(msg.get("presetKey") or "")
        if preset_key:
            pcm = load_preset_speech(session.script_id, preset_key)
            if pcm:
                session.preset_turns += 1
                if preset_key.startswith("flow_"):
                    session.last_preset_key = preset_key
                return pcm
        session.synth_turns += 1
        try:
            pcm = await synthesize_pcm16(
                str(msg.get("text") or ""),
                self._state.configs.get("tts") or {},
                voice_code=session.voice_code,
                http_client=http_client,
                asr_cfg=self._state.configs.get("asr") or {},
                strict=session.real_media,
            )
        except RuntimeError as exc:
            # A line with neither a recording nor a working engine falls back to the last line the customer heard
            log.error("Call %s: line %r has no audio of its own (%s)", session.call_uuid, msg.get("nodeName", ""), exc)
            pcm = b""
        if pcm:
            return pcm
        fallback_key = str(msg.get("fallbackKey") or "")
        if fallback_key and fallback_key != preset_key:
            pcm = load_preset_speech(session.script_id, fallback_key)
            if pcm:
                session.preset_turns += 1
                log.info("Call %s: line %r replays %r instead", session.call_uuid, msg.get("nodeName", ""), fallback_key)
        return pcm

    async def _cleanup_call(self, session: LiveCallSession, *, close_media_stream: bool = True) -> str:
        session.ended = True
        audio_path = ""
        if session.preset_turns or session.synth_turns:
            log.info(
                "Call %s AI lines: %d from pre-recorded audio, %d synthesized",
                session.call_uuid, session.preset_turns, session.synth_turns,
            )
        if session.recorder is not None:
            with contextlib.suppress(Exception):
                audio_path = session.recorder.finalize()
        if session.bg_task and not session.bg_task.done():
            current = asyncio.current_task()
            if session.bg_task is not current:
                session.bg_task.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await session.bg_task
        if session.guard_task and not session.guard_task.done():
            current = asyncio.current_task()
            if session.guard_task is not current:
                session.guard_task.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await session.guard_task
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
