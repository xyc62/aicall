"""AICall Python 3.13 Voice Runtime (stateless execution plane, communicates exclusively with Java Control Plane)."""
from __future__ import annotations

import asyncio
import contextlib
import hmac
import logging
import os
import time
import uuid
from contextlib import asynccontextmanager
from typing import Any
from urllib.parse import urlparse

import httpx
from fastapi import FastAPI, HTTPException, Request, WebSocket
from fastapi.responses import FileResponse, JSONResponse

from .call_executor import LiveCallExecutor
from .cloud_voice import enroll_qianwen_cosyvoice, validate_outbound_url
from .dialogue_engine import DialogueEngine
from .media_engines import BgeSemanticClient, LlmFallbackClient, close_media_pools
from .media_gateway import (
    cleanup_old_recordings,
    count_recordings,
    delete_script_audio,
    delete_voice_assets,
    generate_voice_preview_wav,
    get_recording_path,
    get_script_audio_file,
    get_voice_preview_path,
    get_voice_reference_audio,
    handle_ws_media_connection,
    list_script_audio,
    save_script_audio_bytes,
    save_voice_reference_audio,
    synthesize_script_audio,
    validate_safe_id,
)
from .sip_ua import SipLineManager
from .state import RuntimeState

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
log = logging.getLogger("aicall.voice_runtime")

CONTROL_PLANE_URL = os.getenv("CONTROL_PLANE_URL", "http://127.0.0.1:8080").rstrip("/")
INTERNAL_TOKEN = os.getenv("AICALL_INTERNAL_TOKEN", "aicall-internal-dev-token-32bytes-placeholder")
MEDIA_TOKEN = os.getenv("AICALL_MEDIA_TOKEN", INTERNAL_TOKEN)
APP_ENV = os.getenv("AICALL_ENV", "dev").strip().lower()
# Local WAV recordings are only a short-lived fallback until the Java control plane swaps in the Chitu recording,
# so they are kept for one hour by default (never less than a minute) instead of piling up on disk.
RECORDING_RETENTION_SECONDS = max(60, int(os.getenv("AICALL_RECORDING_RETENTION_SECONDS", "3600")))
# Base64 length of the largest script audio the runtime accepts: 8MiB (8,388,608 bytes) encodes to 11,184,812
# characters. The Java gateway enforces the same bound, so a file the frontend's 8MB check lets through is not
# refused on either side.
SCRIPT_AUDIO_MAX_BASE64_LEN = 11_200_000


async def _validate_probe_url(raw_url: str) -> str | None:
    """Async SSRF guard: block non-http(s) schemes and link-local/metadata/IPv4-mapped IPv6 targets."""
    parsed = urlparse((raw_url or "").strip())
    if parsed.scheme not in ("http", "https"):
        return "仅支持 http 或 https 协议地址"
    if not await validate_outbound_url(raw_url, ("http", "https")):
        return "禁止探测受限元数据或非法主机地址"
    return None


async def _bootstrap_once(state: RuntimeState, sip_manager: SipLineManager | None = None) -> bool:
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    async with httpx.AsyncClient(timeout=4.0, trust_env=False) as client:
        try:
            resp = await client.get(f"{CONTROL_PLANE_URL}/internal/v1/bootstrap", headers=headers)
            if resp.status_code == 200:
                payload = (resp.json() or {}).get("data") or {}
                ver = int(payload.get("infraVersion") or 1)
                applied = state.apply_infra(
                    payload.get("configs") or {},
                    payload.get("lines") or [],
                    infra_version=ver,
                    shield_rules=payload.get("shieldRules"),
                    blacklist_phones=payload.get("blacklistPhones"),
                    compiled_scripts=payload.get("compiledScripts"),
                )
                if applied and sip_manager is not None:
                    await sip_manager.reconcile(state.lines)
                log.info(
                    "Bootstrapped from Java control plane (v%d, applied=%s, %d lines, %d config sections)",
                    ver, applied, len(state.lines), len(state.configs),
                )
                return True
            state.bootstrap_error = f"HTTP {resp.status_code}"
        except Exception as exc:  # noqa: BLE001
            state.bootstrap_error = str(exc)
    return False


async def _bootstrap_loop(state: RuntimeState, sip_manager: SipLineManager | None = None) -> None:
    delay = 1.5
    while not state.bootstrapped:
        if await _bootstrap_once(state, sip_manager):
            return
        log.warning("Control plane bootstrap deferred (%s), retrying in %.1fs", state.bootstrap_error, delay)
        await asyncio.sleep(delay)
        delay = min(delay * 2.0, 15.0)


async def _cleanup_expired_recordings(state: RuntimeState) -> int:
    """Remove local WAV recordings older than RECORDING_RETENTION_SECONDS off the event loop.

    Calls that are still active are never touched: their WAV is only finalized once the call ends.
    """
    removed = await asyncio.to_thread(
        cleanup_old_recordings,
        retention_seconds=RECORDING_RETENTION_SECONDS,
        active_uuids=set(state.active_calls.keys()),
    )
    if removed > 0:
        log.info("Cleaned up %d expired WAV recordings (older than %d seconds)", removed, RECORDING_RETENTION_SECONDS)
    return removed


def create_app(*, auto_bootstrap: bool = True) -> FastAPI:
    if APP_ENV == "prod":
        if len(INTERNAL_TOKEN) < 32 or "dev" in INTERNAL_TOKEN.lower() or "placeholder" in INTERNAL_TOKEN.lower():
            raise RuntimeError("生产环境必须配置 >=32 字节的强随机 AICALL_INTERNAL_TOKEN")
        if len(MEDIA_TOKEN) < 32 or "dev" in MEDIA_TOKEN.lower() or "placeholder" in MEDIA_TOKEN.lower():
            raise RuntimeError("生产环境必须配置 >=32 字节的强随机 AICALL_MEDIA_TOKEN")

    state = RuntimeState()
    dialogue_engine = DialogueEngine()
    bge_client = BgeSemanticClient()
    llm_client = LlmFallbackClient()
    shared_http: list[httpx.AsyncClient | None] = [None]

    async def _notify_with_client(event: dict[str, Any]) -> None:
        headers = {"X-Internal-Token": INTERNAL_TOKEN}
        is_critical = event.get("type") == "call.ended"
        attempts = 3 if is_critical else 1
        client = shared_http[0]
        for idx in range(attempts):
            try:
                if client is not None:
                    resp = await client.post(f"{CONTROL_PLANE_URL}/internal/v1/callbacks/events", headers=headers, json=event)
                else:
                    async with httpx.AsyncClient(timeout=4.0, trust_env=False) as temp_client:
                        resp = await temp_client.post(f"{CONTROL_PLANE_URL}/internal/v1/callbacks/events", headers=headers, json=event)
                if resp.is_success:
                    return
                log.warning("Callback %s returned HTTP %d (attempt %d/%d)", event.get("type"), resp.status_code, idx + 1, attempts)
            except Exception as exc:  # noqa: BLE001
                log.warning("Failed to send callback %s (attempt %d/%d): %s", event.get("type"), idx + 1, attempts, exc)
            if idx + 1 < attempts:
                await asyncio.sleep(0.5 * (idx + 1))

    call_executor = LiveCallExecutor(
        state,
        dialogue_engine,
        _notify_with_client,
        bge_client=bge_client,
        llm_client=llm_client,
        http_client_getter=lambda: shared_http[0],
    )
    bg_tasks: set[asyncio.Task] = set()

    def _spawn(coro) -> asyncio.Task:
        t = asyncio.create_task(coro)
        bg_tasks.add(t)
        t.add_done_callback(bg_tasks.discard)
        return t

    async def _reap_loop() -> None:
        ticks = 0
        while True:
            await asyncio.sleep(60.0)
            ticks += 1
            with contextlib.suppress(Exception):
                before = set(state.active_calls.keys())
                await call_executor.reap_stale_sessions(max_idle_sec=900.0)
                # A reaped session must not leave its telephony leg hanging
                for gone in before - set(state.active_calls.keys()):
                    with contextlib.suppress(Exception):
                        await sip_manager.hangup_call(gone)
            # Local WAV recordings only live for about an hour, so sweep on tick 1 (~1m after startup)
            # and every 10 ticks (~10 minutes) thereafter (active calls skipped)
            if ticks % 10 == 1:
                try:
                    await _cleanup_expired_recordings(state)
                except Exception as exc:  # noqa: BLE001
                    log.warning("Expired WAV recording cleanup failed: %s", exc)

    inbound_locks: dict[str, asyncio.Lock] = {}

    async def _resolve_real_inbound(external_call_id: str, ext: str, peer: str) -> str:
        """Ask Java control plane to match an unsolicited inbound WS/SIP call with per-callId concurrency lock."""
        lock_key = external_call_id or f"{ext}:{peer}"
        lock = inbound_locks.setdefault(lock_key, asyncio.Lock())
        try:
            async with lock:
                existing = call_executor.resolve_call_uuid(external_call_id)
                if call_executor.has_call(existing):
                    return existing
                headers = {"X-Internal-Token": INTERNAL_TOKEN}
                body = {"externalCallId": external_call_id, "ext": ext, "peer": peer}
                cid = ""
                try:
                    client = shared_http[0]
                    if client is not None:
                        resp = await client.post(f"{CONTROL_PLANE_URL}/internal/v1/callbacks/inbound-connect", headers=headers, json=body, timeout=4.0)
                    else:
                        async with httpx.AsyncClient(timeout=4.0, trust_env=False) as temp_client:
                            resp = await temp_client.post(f"{CONTROL_PLANE_URL}/internal/v1/callbacks/inbound-connect", headers=headers, json=body)
                    if not resp.is_success:
                        return ""
                    data = (resp.json() or {}).get("data") or {}
                    if not data.get("accepted"):
                        return ""
                    cid = str(data.get("callUuid") or "")
                    if call_executor.has_call(cid):
                        if external_call_id:
                            call_executor.bind_external_alias(cid, external_call_id)
                        return cid
                    graph = data.get("compiledGraph")
                    if not cid or not isinstance(graph, dict):
                        return ""
                    call_executor.start_call(
                        call_uuid=cid,
                        tenant_id=str(data.get("tenantId") or "1"),
                        script_id=str(data.get("scriptId") or ""),
                        graph=graph,
                        phone=str(data.get("phone") or peer),
                        customer_name=str(data.get("customerName") or "呼入客户"),
                        variables=data.get("variables") or {},
                        auto_customer=False,
                        voice_code=str(data.get("voiceCode") or ""),
                        external_call_id=external_call_id,
                        real_media=True,
                        spawn_fn=_spawn,
                    )
                    return cid
                except Exception as exc:  # noqa: BLE001
                    log.warning("Failed to resolve inbound call %s: %s", external_call_id, exc.__class__.__name__)
                    if cid:
                        with contextlib.suppress(Exception):
                            await _notify_with_client({
                                "eventId": uuid.uuid4().hex,
                                "type": "call.ended",
                                "callUuid": cid,
                                "endReason": "执行面呼入建单失败",
                            })
                    return ""
        finally:
            if not lock.locked() and inbound_locks.get(lock_key) is lock:
                inbound_locks.pop(lock_key, None)

    sip_manager = SipLineManager(
        state=state,
        call_executor=call_executor,
        inbound_resolver=_resolve_real_inbound,
        http_client_getter=lambda: shared_http[0],
    )

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        shared_http[0] = httpx.AsyncClient(timeout=5.0, trust_env=False)
        if auto_bootstrap:
            _spawn(_bootstrap_loop(state, sip_manager))
        _spawn(_reap_loop())
        try:
            yield
        finally:
            for t in list(bg_tasks):
                t.cancel()
            for t in list(bg_tasks):
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
            pending_ws = getattr(state, "_ws_pending_disconnects", None)
            if isinstance(pending_ws, dict):
                for t in list(pending_ws.values()):
                    t.cancel()
                for t in list(pending_ws.values()):
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await t
                pending_ws.clear()
            await sip_manager.stop_all()
            await close_media_pools()
            if shared_http[0] is not None:
                await shared_http[0].aclose()
                shared_http[0] = None

    app = FastAPI(title="AICall Voice Runtime", version="0.1.0", lifespan=lifespan)
    app.state.runtime = state
    app.state.sip_manager = sip_manager

    @app.middleware("http")
    async def internal_auth_guard(request: Request, call_next):
        if request.url.path.startswith("/internal/"):
            token = request.headers.get("X-Internal-Token", "")
            if not hmac.compare_digest(token.encode("utf-8"), INTERNAL_TOKEN.encode("utf-8")):
                return JSONResponse(status_code=401, content={"detail": "Invalid X-Internal-Token"})
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0"
        return response

    @app.get("/health")
    async def public_health():
        return {"service": "aicall-voice-runtime", "status": "UP", "bootstrapped": state.bootstrapped}

    @app.get("/internal/v1/metrics")
    async def internal_metrics():
        snap = state.metrics_snapshot()
        sip_map = sip_manager.status_snapshot()
        enriched_lines = []
        for l in snap.get("lines") or []:
            lid = str(l.get("id") or "")
            st = sip_map.get(lid) or {}
            merged = dict(l)
            if st:
                merged["sipStatus"] = st.get("sipStatus", merged.get("status"))
                merged["registered"] = bool(st.get("registered"))
                merged["sipError"] = st.get("sipError", "")
                merged["localAddr"] = st.get("localAddr", "")
                merged["registeredAt"] = st.get("registeredAt", "")
                merged["status"] = st.get("sipStatus", merged.get("status"))
            enriched_lines.append(merged)
        snap["lines"] = enriched_lines
        snap["registeredLines"] = sum(1 for st in sip_map.values() if st.get("registered"))
        snap["recordingsCount"] = count_recordings()
        snap["bgeStatus"] = bge_client.status_snapshot(state.configs.get("bge") or {})
        return snap

    @app.get("/internal/v1/lines/status")
    async def internal_lines_status():
        return {"lines": sip_manager.status_snapshot()}

    @app.post("/internal/v1/lines/{line_id}/restart")
    async def internal_line_restart(line_id: int):
        res = await sip_manager.restart_line(line_id)
        return {"ok": True, "line": res}

    @app.websocket("/ws/media")
    @app.websocket("/media/ingest")
    async def ws_media_endpoint(ws: WebSocket):
        await handle_ws_media_connection(
            ws,
            state=state,
            call_executor=call_executor,
            expected_token=MEDIA_TOKEN,
            http_client=shared_http[0],
            inbound_resolver=_resolve_real_inbound,
        )

    @app.get("/internal/v1/recordings/{call_uuid}.wav")
    async def internal_get_recording(call_uuid: str):
        try:
            path = get_recording_path(call_uuid)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        if path is None:
            raise HTTPException(404, "通话录音文件不存在")
        return FileResponse(str(path), media_type="audio/wav", filename=f"{call_uuid}.wav")

    @app.get("/internal/v1/voices/{voice_id}/preview.wav")
    async def internal_voice_preview(
        voice_id: str,
        text: str = "您好，这里是智能语音服务平台音色试听样本。",
        voiceCode: str = "",
        kind: str = "auto",
    ):
        try:
            safe_id = validate_safe_id(voice_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        mode = (kind or "auto").strip().lower()
        if mode == "ref":
            ref_found = get_voice_reference_audio(safe_id)
            if ref_found is None:
                raise HTTPException(404, "该音色尚未上传参考样本音频")
            ref_path, ref_mime = ref_found
            return FileResponse(str(ref_path), media_type=ref_mime, filename=ref_path.name)

        if mode == "auto":
            # Always prefer real uploaded reference sample over generic cached preview
            ref_found = get_voice_reference_audio(safe_id)
            if ref_found is not None:
                ref_path, ref_mime = ref_found
                return FileResponse(str(ref_path), media_type=ref_mime, filename=ref_path.name)

        path = get_voice_preview_path(safe_id)
        if path is None:
            path = await generate_voice_preview_wav(
                safe_id,
                text[:120],
                state.configs.get("tts") or {},
                voice_code=(voiceCode or "").strip(),
                http_client=shared_http[0],
                asr_cfg=state.configs.get("asr") or {},
            )
        return FileResponse(str(path), media_type="audio/wav", filename=f"voice-{safe_id}.wav")

    @app.get("/internal/v1/voices/{voice_id}/reference")
    async def internal_voice_reference(voice_id: str):
        try:
            safe_id = validate_safe_id(voice_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        ref_found = get_voice_reference_audio(safe_id)
        if ref_found is None:
            raise HTTPException(404, "参考样本音频不存在")
        ref_path, ref_mime = ref_found
        return FileResponse(str(ref_path), media_type=ref_mime, filename=ref_path.name)

    @app.post("/internal/v1/voices/{voice_id}/reference")
    async def internal_upload_voice_reference(voice_id: str, body: dict[str, Any]):
        import base64

        try:
            safe_id = validate_safe_id(voice_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

        b64 = str(body.get("audioBase64") or "").strip()
        if "," in b64 and b64.lower().startswith("data:"):
            b64 = b64.split(",", 1)[1]
        enroll_url = str(body.get("enrollAudioUrl") or "").strip()
        provider_engine = str(body.get("providerEngine") or "qianwen").strip().lower()
        prefix = str(body.get("prefix") or f"v{safe_id}").strip()
        existing_voice_id = str(body.get("providerVoiceId") or "").strip()

        meta: dict[str, Any] = {}
        ref_raw_bytes: bytes | None = None
        ref_mime_type = "audio/wav"
        if b64:
            if len(b64) > 16_800_000:
                raise HTTPException(422, "克隆参考音频大小不能超过 12MB")
            file_name = str(body.get("fileName") or "")
            ext = file_name.rsplit(".", 1)[-1] if "." in file_name else str(body.get("ext") or "")
            mime_type = str(body.get("mimeType") or "")
            try:
                dur_sec = max(0.0, float(body.get("durationSec") or 0.0))
            except (ValueError, TypeError):
                dur_sec = 0.0

            def _decode_and_save() -> tuple[dict[str, Any], bytes]:
                try:
                    raw_bytes = base64.b64decode(b64, validate=True)
                except Exception as exc:
                    raise ValueError("参考音频 Base64 编码格式非法") from exc
                saved = save_voice_reference_audio(
                    safe_id,
                    raw_bytes,
                    ext,
                    mime_type=mime_type,
                    duration_sec=dur_sec,
                )
                return saved, raw_bytes

            try:
                meta, ref_raw_bytes = await asyncio.to_thread(_decode_and_save)
                ref_mime_type = str(meta.get("contentType") or "audio/wav")
            except ValueError as exc:
                raise HTTPException(422, str(exc)) from exc

        provider_voice_id = existing_voice_id
        provider_status = "ready" if provider_voice_id else "local_ref"
        enroll_detail = "已绑定已有云端复刻音色 ID" if provider_voice_id else "参考音频已归档至本地"

        tts_cfg = state.configs.get("tts") or {}
        has_qianwen_key = bool(str(tts_cfg.get("qianwenApiKey") or "").strip())
        if not provider_voice_id and provider_engine == "qianwen" and (enroll_url or (ref_raw_bytes and has_qianwen_key)):
            enroll_res = await enroll_qianwen_cosyvoice(
                tts_cfg,
                prefix=prefix,
                audio_url=enroll_url,
                ref_audio_bytes=ref_raw_bytes if not enroll_url else None,
                ref_mime=ref_mime_type,
                http_client=shared_http[0],
            )
            provider_status = str(enroll_res.get("providerStatus") or "local_ref")
            enroll_detail = str(enroll_res.get("detail") or enroll_detail)
            if enroll_res.get("enrolled") and enroll_res.get("providerVoiceId"):
                provider_voice_id = str(enroll_res["providerVoiceId"])

        return {
            "ok": True,
            "voiceId": safe_id,
            "refAudioPath": meta.get("refAudioPath", ""),
            "speechSeconds": meta.get("speechSeconds", 0.0),
            "sizeBytes": meta.get("sizeBytes", 0),
            "contentType": meta.get("contentType", ""),
            "providerVoiceId": provider_voice_id,
            "providerStatus": provider_status,
            "enrollDetail": enroll_detail,
        }

    @app.delete("/internal/v1/voices/{voice_id}")
    async def internal_delete_voice_assets(voice_id: str):
        try:
            deleted = delete_voice_assets(voice_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        return {"ok": True, "deleted": deleted, "voiceId": voice_id}

    @app.get("/internal/v1/script-audio/{script_id}")
    async def internal_list_script_audio(script_id: str):
        try:
            items = list_script_audio(script_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        return {"scriptId": script_id, "items": items}

    @app.get("/internal/v1/script-audio/{script_id}/{item_key}")
    async def internal_get_script_audio(script_id: str, item_key: str):
        try:
            found = get_script_audio_file(script_id, item_key)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        if found is None:
            raise HTTPException(404, "该话术条目的音频文件不存在，请先录音、合成或克隆")
        path, mime = found
        return FileResponse(str(path), media_type=mime, filename=path.name)

    @app.post("/internal/v1/script-audio/{script_id}/{item_key}/synthesize")
    async def internal_synth_script_audio(script_id: str, item_key: str, body: dict[str, Any]):
        text = str(body.get("text") or "").strip()
        voice_code = str(body.get("voiceCode") or "").strip()
        mode = str(body.get("mode") or "tts").strip().lower()
        voice_profile_id = str(body.get("voiceProfileId") or "").strip()
        provider_engine = str(body.get("providerEngine") or "").strip().lower()
        source = "clone" if mode == "clone" else "tts"
        try:
            meta = await synthesize_script_audio(
                script_id,
                item_key,
                text,
                state.configs.get("tts") or {},
                voice_code=voice_code,
                source=source,
                voice_profile_id=voice_profile_id,
                provider_engine=provider_engine,
                http_client=shared_http[0],
                asr_cfg=state.configs.get("asr") or {},
            )
            return {"ok": True, "item": meta}
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        except RuntimeError as exc:
            log.warning("Script audio synthesize failed (%s/%s): %s", script_id, item_key, exc)
            raise HTTPException(502, str(exc)) from exc
        except Exception as exc:  # noqa: BLE001
            log.warning("Script audio synthesize failed (%s/%s): %s", script_id, item_key, exc.__class__.__name__)
            raise HTTPException(502, f"语音合成失败: {exc.__class__.__name__}") from exc

    @app.post("/internal/v1/script-audio/{script_id}/{item_key}/upload")
    async def internal_upload_script_audio(script_id: str, item_key: str, body: dict[str, Any]):
        import base64

        b64 = str(body.get("audioBase64") or "").strip()
        if "," in b64 and b64.lower().startswith("data:"):
            b64 = b64.split(",", 1)[1]
        if not b64:
            raise HTTPException(422, "缺少音频 Base64 内容")
        # 8MiB encodes to 11,184,812 Base64 characters: the same bound as the Java gateway, so that a file the
        # frontend's 8MB check lets through is not refused on either side
        if len(b64) > SCRIPT_AUDIO_MAX_BASE64_LEN:
            raise HTTPException(422, "单条话术音频大小不能超过 8MB")
        try:
            raw = base64.b64decode(b64, validate=True)
        except Exception as exc:
            raise HTTPException(422, "音频 Base64 编码格式非法") from exc
        file_name = str(body.get("fileName") or "")
        ext = file_name.rsplit(".", 1)[-1] if "." in file_name else str(body.get("ext") or "")
        mime_type = str(body.get("mimeType") or "")
        try:
            duration_ms = max(0, int(body.get("durationMs") or 0))
        except (ValueError, TypeError):
            duration_ms = 0
        try:
            meta = save_script_audio_bytes(
                script_id,
                item_key,
                raw,
                ext,
                mime_type=mime_type,
                source="record",
                duration_ms=duration_ms,
            )
            return {"ok": True, "item": meta}
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

    @app.delete("/internal/v1/script-audio/{script_id}/{item_key}")
    async def internal_delete_script_audio(script_id: str, item_key: str):
        try:
            deleted = delete_script_audio(script_id, item_key)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc
        return {"ok": True, "deleted": deleted, "key": item_key}

    @app.post("/internal/v1/bootstrap/retry")
    async def internal_bootstrap_retry():
        ok = await _bootstrap_once(state, sip_manager)
        return {"ok": ok, "bootstrapped": state.bootstrapped, "error": state.bootstrap_error}

    @app.post("/internal/v1/infra/reload")
    async def internal_infra_reload(body: dict[str, Any]):
        configs = body.get("configs") or {}
        lines = body.get("lines") or []
        ver = int(body.get("infraVersion") or 0)
        applied = state.apply_infra(
            configs,
            lines,
            infra_version=ver,
            shield_rules=body.get("shieldRules"),
            blacklist_phones=body.get("blacklistPhones"),
            compiled_scripts=body.get("compiledScripts"),
        )
        if applied:
            await sip_manager.reconcile(state.lines)
        log.info("Hot-reloaded infra from Java (v%d, applied=%s, %d lines, %d scripts)", ver, applied, len(lines), len(state.compiled_scripts))
        return {
            "synced": True,
            "applied": applied,
            "loadedLines": len(state.lines),
            "configSections": len(state.configs),
            "compiledScripts": len(state.compiled_scripts),
            "sipLines": sip_manager.status_snapshot(),
        }

    @app.post("/internal/v1/scripts/load")
    async def internal_scripts_load(body: dict[str, Any]):
        sid = state.load_script(body)
        if not sid:
            raise HTTPException(422, "Missing scriptId in compiledGraph")
        log.info("Loaded compiled script %s (hash=%s)", sid, str(body.get("compiledHash") or "")[:8])
        return {"loaded": True, "scriptId": sid, "compiledScripts": len(state.compiled_scripts)}

    @app.delete("/internal/v1/scripts/{script_id}")
    async def internal_scripts_evict(script_id: str):
        existed = state.compiled_scripts.pop(str(script_id), None) is not None
        return {"evicted": existed, "scriptId": str(script_id), "compiledScripts": len(state.compiled_scripts)}

    @app.post("/internal/v1/sim/start")
    async def internal_sim_start(body: dict[str, Any]):
        # P0-3 Fix: Never overwrite production state.compiled_scripts with draft simulation graphs
        graph = body.get("compiledGraph")
        if not graph:
            sid = str(body.get("scriptId") or "")
            graph = state.compiled_scripts.get(sid)
        if not graph:
            raise HTTPException(404, "未找到已编译的话术图，请先重载话术")
        try:
            tenant_id = str(body.get("tenantId") or "1")
            return dialogue_engine.start_session(graph, body.get("variables") or {}, tenant_id=tenant_id)
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

    @app.post("/internal/v1/sim/turn")
    async def internal_sim_turn(body: dict[str, Any]):
        session_id = str(body.get("sessionId") or "")
        text = str(body.get("text") or "")
        tenant_id = str(body.get("tenantId")) if body.get("tenantId") is not None else None
        script_id = str(body.get("scriptId")) if body.get("scriptId") is not None else None
        try:
            client_epoch = int(body["clientEpoch"]) if body.get("clientEpoch") is not None else None
            playback_pct = int(body.get("playbackProgressPct", 100))
        except (ValueError, TypeError) as exc:
            raise HTTPException(422, "clientEpoch 或 playbackProgressPct 参数非法") from exc
        ai_speaking = bool(body.get("aiSpeaking", False))
        utterance_id = body.get("utteranceId")
        try:
            return await dialogue_engine.step_session(
                session_id,
                text,
                tenant_id=tenant_id,
                script_id=script_id,
                shield_rules=state.shield_rules,
                client_epoch=client_epoch,
                ai_speaking=ai_speaking,
                playback_progress_pct=playback_pct,
                utterance_id=str(utterance_id) if utterance_id else None,
                engine_configs=state.configs,
                bge_client=bge_client,
                llm_client=llm_client,
                http_client=shared_http[0],
            )
        except KeyError as exc:
            raise HTTPException(404, str(exc)) from exc

    @app.post("/internal/v1/sim/batch")
    async def internal_sim_batch(body: dict[str, Any]):
        graph = body.get("compiledGraph")
        if not graph:
            sid = str(body.get("scriptId") or "")
            graph = state.compiled_scripts.get(sid)
        if not graph:
            raise HTTPException(404, "未找到已编译的话术图，请先重载话术")
        try:
            tenant_id = str(body.get("tenantId") or "1")
            return await dialogue_engine.run_batch_regression(
                graph, state.shield_rules, tenant_id=tenant_id, engine_configs=state.configs
            )
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

    @app.post("/internal/v1/calls/start")
    async def internal_calls_start(body: dict[str, Any]):
        call_uuid = str(body.get("callUuid") or "")
        if not call_uuid:
            raise HTTPException(422, "Missing callUuid")
        sid = str(body.get("scriptId") or "")
        graph = body.get("compiledGraph") or state.compiled_scripts.get(sid)
        if not graph:
            raise HTTPException(404, "未找到已编译话术图，无法发起呼叫")
        try:
            line_obj = body.get("line") if isinstance(body.get("line"), dict) else {}
            voice_code = str(body.get("voiceCode") or line_obj.get("voiceCode") or "")
            dial_mode = str(body.get("dialMode") or line_obj.get("dialMode") or "sim").strip().lower()
            phone = str(body.get("phone") or "")
            started = call_executor.start_call(
                call_uuid=call_uuid,
                tenant_id=str(body.get("tenantId") or "1"),
                script_id=sid,
                graph=graph,
                phone=phone,
                customer_name=str(body.get("customerName") or ""),
                variables=body.get("variables") or {},
                auto_customer=bool(body.get("autoCustomer", False)),
                voice_code=voice_code,
                external_call_id=str(body.get("externalCallId") or ""),
                real_media=bool(body.get("realMedia", False) or dial_mode == "sip_rtp"),
                spawn_fn=_spawn,
            )
            if not started.get("accepted", True):
                raise HTTPException(502, str(started.get("detail") or "呼叫被语音执行面拒绝"))
            if dial_mode == "sip_rtp":
                lid = int(line_obj.get("id") or body.get("lineId") or 0)
                try:
                    sip_cid = await sip_manager.dial_outbound(lid, phone, call_uuid)
                    started["externalCallId"] = sip_cid
                except RuntimeError as exc:
                    with contextlib.suppress(Exception):
                        await call_executor.control_call(call_uuid, "hangup", str(exc))
                    raise HTTPException(502, str(exc)) from exc
            return started
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

    @app.post("/internal/v1/calls/{call_uuid}/alias")
    async def internal_calls_alias(call_uuid: str, body: dict[str, Any]):
        ext_id = str(body.get("externalCallId") or "").strip()
        ok = call_executor.bind_external_alias(call_uuid, ext_id)
        if not ok:
            raise HTTPException(404, "活跃通话不存在或外部会话标识为空")
        return {"ok": True, "callUuid": call_uuid, "externalCallId": ext_id}

    @app.post("/internal/v1/calls/{call_uuid}/control")
    async def internal_calls_control(call_uuid: str, body: dict[str, Any]):
        action = str(body.get("action") or "")
        text = str(body.get("text") or "")
        try:
            res = await call_executor.control_call(call_uuid, action, text)
            reply_pcm = res.get("_replyPcm") if isinstance(res, dict) else None
            if action == "hangup":
                await sip_manager.hangup_call(call_uuid)
            elif action == "handover":
                sip_manager.mute_call(call_uuid)
            elif action == "resume_ai":
                sip_manager.resume_call(call_uuid)
            elif action == "agent_say" and reply_pcm:
                sip_manager.send_agent_audio(call_uuid, reply_pcm)
            if isinstance(res, dict) and "_replyPcm" in res:
                res = {k: v for k, v in res.items() if k != "_replyPcm"}
            return res
        except KeyError as exc:
            raise HTTPException(404, str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(422, str(exc)) from exc

    @app.post("/internal/v1/voices/pregen")
    async def internal_voices_pregen(body: dict[str, Any]):
        vid = str(body.get("voiceId") or "")
        if not vid:
            raise HTTPException(422, "Missing voiceId")
        existing = state.pregen_jobs.get(vid)
        if existing and existing.get("status") == "running":
            return {"accepted": False, "detail": "该音色预生成已在运行中", "job": existing}
        job = {
            "voiceId": body.get("voiceId"),
            "username": body.get("username"),
            "versionNo": body.get("versionNo"),
            "providerEngine": body.get("providerEngine", "qianwen"),
            "status": "running",
            "queuedAt": time.time(),
        }
        state.record_pregen(vid, job)

        async def _finish_pregen():
            try:
                sample_text = str(body.get("sampleText") or f"您好，我是音色 {body.get('username') or vid}，已完成预生成语音合成。")
                await generate_voice_preview_wav(
                    vid,
                    sample_text,
                    state.configs.get("tts") or {},
                    voice_code=str(body.get("voiceCode") or ""),
                    http_client=shared_http[0],
                    asr_cfg=state.configs.get("asr") or {},
                )
                job["status"] = "completed"
            except Exception as exc:  # noqa: BLE001
                log.warning("Voice pregen failed for %s: %s", vid, exc.__class__.__name__)
                job["status"] = "failed"
                job["error"] = f"语音预生成失败: {exc.__class__.__name__}"
            finally:
                job["finishedAt"] = time.time()
                await _notify_with_client({
                    "eventId": uuid.uuid4().hex,
                    "type": "pregen.completed",
                    "voiceId": body.get("voiceId"),
                    "username": body.get("username"),
                    "versionNo": body.get("versionNo"),
                    "status": job["status"],
                })

        _spawn(_finish_pregen())
        return {"accepted": True, "job": job}

    @app.post("/internal/v1/health/{target}")
    async def internal_health_probe(target: str, body: dict[str, Any]):
        t = target.strip().lower()
        t0 = time.monotonic()
        if t == "bge":
            url = str(body.get("url") or "").rstrip("/")
            if not url:
                return {"ok": False, "target": t, "detail": "请先填写 BGE 向量服务地址"}
            return await _http_get_probe(t, f"{url}/health", t0)
        if t == "llm":
            base_url = str(body.get("baseUrl") or "").rstrip("/")
            api_key = str(body.get("apiKey") or "").strip()
            model = str(body.get("model") or "").strip()
            if not (base_url and api_key and model):
                return {"ok": False, "target": t, "detail": "LLM 接口地址、API Key 与模型三项须填写完整"}
            err = await _validate_probe_url(base_url)
            if err:
                return {"ok": False, "target": t, "detail": err}
            try:
                async with httpx.AsyncClient(timeout=8.0, trust_env=False) as client:
                    resp = await client.post(
                        f"{base_url}/chat/completions",
                        headers={"Authorization": f"Bearer {api_key}"},
                        json={
                            "model": model,
                            "messages": [{"role": "user", "content": "ping"}],
                            "max_tokens": 4,
                            "stream": False,
                        },
                    )
                ms = int((time.monotonic() - t0) * 1000)
                ok = resp.status_code == 200
                return {
                    "ok": ok,
                    "target": t,
                    "latencyMs": ms,
                    "detail": f"HTTP {resp.status_code} ({ms}ms)" if ok else f"上游返回 HTTP {resp.status_code} ({ms}ms)，请检查密钥或模型名",
                }
            except Exception as exc:  # noqa: BLE001
                return {"ok": False, "target": t, "detail": f"连接失败: {exc.__class__.__name__}"}
        if t == "asr":
            provider = str(body.get("provider") or "aliyun").lower()
            if provider == "sensevoice":
                url = str(body.get("sensevoiceUrl") or "").rstrip("/")
                return await _http_get_probe(t, f"{url}/health", t0) if url else {"ok": False, "target": t, "detail": "未配置 SenseVoice 地址"}
            if provider == "firered":
                url = str(body.get("fireredUrl") or "").rstrip("/")
                return await _http_get_probe(t, f"{url}/health", t0) if url else {"ok": False, "target": t, "detail": "未配置 FireRed 地址"}
            if provider == "tencent":
                has_appid = bool(str(body.get("tencentAppId") or body.get("tencentAsrAppid") or "").strip())
                has_keys = bool(str(body.get("tencentSecretId") or "").strip() and str(body.get("tencentSecretKey") or "").strip())
                configured = has_appid and has_keys
                return {
                    "ok": configured,
                    "target": t,
                    "detail": "腾讯云 ASR AppId、SecretId 与 SecretKey 已配置" if configured else "请完整填写腾讯云 ASR AppId、SecretId 与 SecretKey",
                }
            has_app_key = bool(str(body.get("aliyunAppKey") or "").strip())
            has_token = bool(str(body.get("aliyunNlsToken") or "").strip())
            has_aksk = bool(str(body.get("aliyunAccessKeyId") or "").strip() and str(body.get("aliyunAccessKeySecret") or "").strip())
            configured = has_app_key and (has_token or has_aksk)
            mode_label = "AK/SK 自动换 Token" if has_aksk else "静态 Token"
            return {
                "ok": configured,
                "target": t,
                "detail": f"阿里云 NLS AppKey 与 {mode_label} 已配置" if configured else "尚未填写阿里云 NLS AppKey 及 Token（或 AK/SK）",
            }
        if t in ("tts", "clone"):
            provider = str(body.get("provider") or "").lower()
            engine = str(body.get("cloneEngine") or provider or "qianwen").lower()
            if engine == "local":
                url = str(body.get("breezeUrl") or "").rstrip("/")
                return await _http_get_probe(t, f"{url}/health", t0) if url else {"ok": False, "target": t, "detail": "未配置本地 Breeze 地址"}
            if provider == "aliyun" or engine == "aliyun":
                asr_cfg = state.configs.get("asr") or {}
                has_app_key = bool(str(body.get("aliyunAppKey") or asr_cfg.get("aliyunAppKey") or "").strip())
                has_token = bool(str(body.get("aliyunNlsToken") or asr_cfg.get("aliyunNlsToken") or "").strip())
                has_aksk = bool(
                    str(body.get("aliyunAccessKeyId") or asr_cfg.get("aliyunAccessKeyId") or "").strip()
                    and str(body.get("aliyunAccessKeySecret") or asr_cfg.get("aliyunAccessKeySecret") or "").strip()
                )
                ok = has_app_key and (has_token or has_aksk)
                return {
                    "ok": ok,
                    "target": t,
                    "detail": "阿里云 NLS TTS 凭证已配置" if ok else "尚未配置阿里云 NLS AppKey 及 Token（或 AK/SK）",
                }
            has_key = bool(str(body.get("qianwenApiKey") or "").strip())
            return {
                "ok": has_key,
                "target": t,
                "detail": "千问复刻 API Key 已配置" if has_key else "尚未填写千问复刻 API Key",
            }
        raise HTTPException(422, f"Unsupported health probe target: {target}")

    return app


async def _http_get_probe(target: str, url: str, t0: float) -> dict[str, Any]:
    err = await _validate_probe_url(url)
    if err:
        return {"ok": False, "target": target, "detail": err}
    try:
        async with httpx.AsyncClient(timeout=3.0, trust_env=False) as client:
            resp = await client.get(url)
        ms = int((time.monotonic() - t0) * 1000)
        return {
            "ok": resp.status_code == 200,
            "target": target,
            "latencyMs": ms,
            "detail": f"HTTP {resp.status_code} ({ms}ms)",
        }
    except Exception as exc:  # noqa: BLE001
        return {"ok": False, "target": target, "detail": f"探测失败: {exc.__class__.__name__}"}


app = create_app()
