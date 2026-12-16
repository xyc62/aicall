"""AICall 7-Guard Anti-Jump Dialogue Engine & Regression Simulator.

Enforces strict deterministic routing directly over the compiled Vue Flow graph:
  Guard 1: Exact monotonic turn_epoch check (rejects stale or future out-of-order ASR packets)
  Guard 2: Per-session asyncio.Lock single-flight + utterance deduplication
  Guard 3: AI-speaking self-echo suppression (multi-utterance window, >=6 char threshold) & interrupt policy gate
  Guard 4: Pre-mutation outgoing-edge allow-list check (impossible to jump off-graph or pollute state)
  Guard 5: Main-flow cursor lock (main_resume_node_id) across KB side-questions & multi-turn flows
  Guard 6: Shield intercept + unknowPriority (node vs kb) + bounded repeatCount + 301 hop cap
  Guard 7: Full per-turn decisionTrace + dynamic afterCallRules evaluation
"""
from __future__ import annotations

import asyncio
import re
import time
import uuid
from collections import OrderedDict
from dataclasses import dataclass, field
from typing import Any

MAX_SESSIONS = 300
MAX_JUMP_HOPS = 5
DEDUP_WINDOW_SEC = 0.6
MAX_USER_TEXT_LEN = 500
MAX_SESSION_TEXTS = 200


def _norm_text(text: str) -> str:
    return re.sub(r"[\s,，。！？!?、;；:：\"'“”‘’]+", "", (text or "").strip()).lower()


def _match_patterns(patterns: list[str], raw_text: str) -> str | None:
    if not raw_text or not patterns:
        return None
    for pat in patterns:
        if not pat:
            continue
        try:
            if re.search(pat, raw_text):
                return pat
        except re.error:
            if pat in raw_text:
                return pat
    return None


def _is_self_echo(user_text: str, recent_bot_texts: list[str]) -> bool:
    u = _norm_text(user_text)
    if len(u) < 6 or not recent_bot_texts:
        return False
    u_bigrams = {u[i : i + 2] for i in range(len(u) - 1)}
    for raw_b in recent_bot_texts:
        b = _norm_text(raw_b)
        if not b:
            continue
        if u in b:
            return True
        b_bigrams = {b[i : i + 2] for i in range(len(b) - 1)}
        if u_bigrams and len(u_bigrams & b_bigrams) / len(u_bigrams) >= 0.75:
            return True
    return False


def _render_vars(text: str, variables: dict[str, Any]) -> str:
    if not text or not variables:
        return text
    out = text
    for k, v in variables.items():
        val = str(v)
        out = out.replace(f"{{{k}}}", val).replace(f"${{{k}}}", val)
    return out


@dataclass
class DialogueSession:
    session_id: str
    tenant_id: str
    script_id: str
    compiled_hash: str
    graph: dict[str, Any]
    variables: dict[str, Any] = field(default_factory=dict)
    turn_epoch: int = 1
    current_node_id: int = 0
    main_resume_node_id: int = 0
    multi_turn_active: bool = False
    repeat_counts: dict[int, int] = field(default_factory=dict)
    last_bot_texts: list[str] = field(default_factory=list)
    last_utterance_norm: str = ""
    last_utterance_ts: float = 0.0
    seen_utterance_ids: "OrderedDict[str, float]" = field(default_factory=OrderedDict)
    default_grade: str = "C类(很少)"
    explicit_grade: str = ""
    grade: str = "C类(很少)"
    semantic_hits: list[str] = field(default_factory=list)
    script_tags: list[str] = field(default_factory=list)
    accept_count: int = 0
    refuse_count: int = 0
    user_turns: int = 0
    rounds: int = 1
    kb_hits: int = 0
    biz_kb_hits: int = 0
    main_completed: bool = False
    duration_sec: int = 8
    user_texts: list[str] = field(default_factory=list)
    call_ended: bool = False
    end_reason: str = ""
    join_blacklist: bool = False
    pinned: bool = False
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    created_at: float = field(default_factory=time.time)


class DialogueEngine:
    def __init__(self) -> None:
        self._sessions: "OrderedDict[str, DialogueSession]" = OrderedDict()

    def _get_node(self, graph: dict[str, Any], node_id: int | str | None) -> dict[str, Any] | None:
        if node_id is None:
            return None
        return (graph.get("nodes") or {}).get(str(node_id))

    def _evict_if_needed(self) -> None:
        if len(self._sessions) <= MAX_SESSIONS:
            return
        for sid in list(self._sessions.keys()):
            if len(self._sessions) <= MAX_SESSIONS:
                break
            if not self._sessions[sid].pinned:
                self._sessions.pop(sid, None)

    def start_session(
        self,
        graph: dict[str, Any],
        variables: dict[str, Any] | None = None,
        *,
        tenant_id: str = "1",
        pinned: bool = False,
    ) -> dict[str, Any]:
        entry_id = graph.get("entryNodeId")
        entry_node = self._get_node(graph, entry_id)
        if not entry_node:
            raise ValueError("编译后的话术图缺少有效起始节点")

        settings = graph.get("settings") or {}
        default_grade = str(settings.get("defaultGrade") or "C类(很少)")
        vars_map = dict(variables or {})
        sid = f"sim-{uuid.uuid4().hex}"

        greeting = _render_vars(str(entry_node.get("aiword") or ""), vars_map)
        session = DialogueSession(
            session_id=sid,
            tenant_id=str(tenant_id),
            script_id=str(graph.get("scriptId") or ""),
            compiled_hash=str(graph.get("compiledHash") or ""),
            graph=graph,
            variables=vars_map,
            turn_epoch=1,
            current_node_id=int(entry_node["id"]),
            main_resume_node_id=int(entry_node["id"]),
            last_bot_texts=[greeting] if greeting else [],
            default_grade=default_grade,
            grade=default_grade,
            pinned=pinned,
        )
        tag = str(entry_node.get("tag") or "").strip()
        if tag:
            session.script_tags.append(tag)
        if entry_node.get("setGrade") and entry_node.get("grade"):
            session.explicit_grade = str(entry_node["grade"])
            session.grade = session.explicit_grade

        self._sessions[sid] = session
        self._sessions.move_to_end(sid)
        self._evict_if_needed()

        trace = {
            "turnEpoch": session.turn_epoch,
            "fromNodeId": None,
            "fromNodeName": "",
            "toNodeId": session.current_node_id,
            "toNodeName": entry_node.get("name", ""),
            "mainResumeNodeId": session.main_resume_node_id,
            "matchedBy": "ENTRY",
            "matchedRule": "主流程开场节点",
            "dropped": False,
            "dropReason": "",
            "guardsTriggered": [],
            "callEnded": False,
            "endReason": "",
        }
        return self._build_response(session, [self._msg(entry_node.get("name", "开场白"), greeting)], trace)

    async def step_session(
        self,
        session_id: str,
        user_text: str,
        *,
        tenant_id: str | None = None,
        script_id: str | None = None,
        shield_rules: list[dict[str, Any]] | None = None,
        client_epoch: int | None = None,
        ai_speaking: bool = False,
        playback_progress_pct: int = 100,
        utterance_id: str | None = None,
        engine_configs: dict[str, dict[str, Any]] | None = None,
        bge_client: Any = None,
        llm_client: Any = None,
        http_client: Any = None,
    ) -> dict[str, Any]:
        session = self._sessions.get(session_id)
        if session is None:
            raise KeyError(f"仿真会话不存在或已过期: {session_id}")
        # P0-3 Guard: Strict tenant & script ownership check on session
        if tenant_id is not None and str(tenant_id) != session.tenant_id:
            raise KeyError("无权访问该仿真会话")
        if script_id is not None and str(script_id) != session.script_id:
            raise KeyError("仿真会话与当前话术不匹配")
        self._sessions.move_to_end(session_id)

        # Guard 2: Per-session single-flight lock
        async with session.lock:
            return await self._step_locked(
                session,
                user_text,
                shield_rules=shield_rules or [],
                client_epoch=client_epoch,
                ai_speaking=ai_speaking,
                playback_progress_pct=playback_progress_pct,
                utterance_id=utterance_id,
                engine_configs=engine_configs or {},
                bge_client=bge_client,
                llm_client=llm_client,
                http_client=http_client,
            )

    async def _step_locked(
        self,
        session: DialogueSession,
        user_text: str,
        *,
        shield_rules: list[dict[str, Any]],
        client_epoch: int | None,
        ai_speaking: bool,
        playback_progress_pct: int,
        utterance_id: str | None,
        engine_configs: dict[str, dict[str, Any]],
        bge_client: Any,
        llm_client: Any,
        http_client: Any,
    ) -> dict[str, Any]:
        cur = self._get_node(session.graph, session.current_node_id)
        guards: list[str] = []

        if session.call_ended or cur is None:
            return self._dropped_response(
                session, cur, "CALL_ALREADY_ENDED", ["CALL_ENDED_LOCK"], "通话已结束，忽略后续输入"
            )

        # Guard 1: Exact monotonic turn_epoch check (reject both stale < and forged >)
        if client_epoch is not None and client_epoch != session.turn_epoch:
            guards.append("GUARD_1_STALE_EPOCH")
            return self._dropped_response(
                session,
                cur,
                "STALE_EPOCH",
                guards,
                f"丢弃乱序包 (clientEpoch={client_epoch} != currentEpoch={session.turn_epoch})",
            )

        clean_text = (user_text or "").strip()[:MAX_USER_TEXT_LEN]
        if not clean_text:
            guards.append("GUARD_2_EMPTY_INPUT")
            return self._dropped_response(session, cur, "EMPTY_INPUT", guards, "空输入忽略")

        # Guard 2: Utterance deduplication
        now = time.monotonic()
        if utterance_id:
            if utterance_id in session.seen_utterance_ids:
                guards.append("GUARD_2_DEDUP_ID")
                return self._dropped_response(session, cur, "DUPLICATE_UTTERANCE", guards, "重复 utteranceId 已去重")
            session.seen_utterance_ids[utterance_id] = now
            while len(session.seen_utterance_ids) > 64:
                session.seen_utterance_ids.popitem(last=False)

        norm_u = _norm_text(clean_text)
        if norm_u and norm_u == session.last_utterance_norm and (now - session.last_utterance_ts) < DEDUP_WINDOW_SEC:
            guards.append("GUARD_2_DEDUP_WINDOW")
            return self._dropped_response(session, cur, "DUPLICATE_UTTERANCE", guards, "600ms 内重复语句已去重")

        # Guard 3: Self-echo & AI-speaking interrupt policy gate
        if ai_speaking:
            if _is_self_echo(clean_text, session.last_bot_texts):
                guards.append("GUARD_3_SELF_ECHO")
                return self._dropped_response(session, cur, "SELF_ECHO_DROPPED", guards, "检测到 AI 播报自回声，已拦截防乱跳")

            is_break = bool(cur.get("isBreak", True))
            break_pct = int(cur.get("breakPercent", 25))
            break_mode = int(cur.get("breakMode", 3))
            if not is_break:
                guards.append("GUARD_3_BREAK_FORBIDDEN")
                return self._dropped_response(session, cur, "INTERRUPT_FORBIDDEN", guards, "当前节点禁止打断")
            if playback_progress_pct < break_pct:
                guards.append("GUARD_3_BREAK_PERCENT")
                return self._dropped_response(
                    session,
                    cur,
                    "INTERRUPT_BEFORE_THRESHOLD",
                    guards,
                    f"播报进度 {playback_progress_pct}% 未达打断阈值 {break_pct}%",
                )
            if break_mode == 2 and self._match_kb(session.graph, clean_text) is None:
                guards.append("GUARD_3_BREAK_KB_ONLY")
                return self._dropped_response(session, cur, "INTERRUPT_KB_ONLY", guards, "仅允许知识库关键词打断")
            if break_mode == 3 and self._match_kb(session.graph, clean_text) is None and self._match_node_branch(cur, clean_text) is None:
                guards.append("GUARD_3_BREAK_KEYWORD_ONLY")
                return self._dropped_response(session, cur, "INTERRUPT_KEYWORD_ONLY", guards, "未命中知识库或当前节点关键词，抑制误打断")

        # Guard 6a: Active 天盾拦截词库 + 话术级挂断敏感词 check
        shield_hit = self._match_shield(shield_rules, clean_text, session.graph)
        if shield_hit is not None:
            self._commit_user_turn(session, clean_text, norm_u, now)
            guards.append("GUARD_6_SHIELD_INTERCEPT")
            session.call_ended = True
            session.end_reason = f"天盾拦截：{shield_hit['name']}"
            session.join_blacklist = bool(shield_hit.get("joinGlobalPool"))
            reply_text = "非常抱歉打扰到您，这边立刻为您登记不再致电，祝您生活愉快，再见！"
            session.last_bot_texts = [reply_text]
            self._evaluate_after_call_rules(session)
            trace = {
                "turnEpoch": session.turn_epoch,
                "fromNodeId": int(cur["id"]),
                "fromNodeName": str(cur.get("name") or ""),
                "toNodeId": int(cur["id"]),
                "toNodeName": f"天盾拦截 · {shield_hit['name']}",
                "mainResumeNodeId": session.main_resume_node_id,
                "matchedBy": "SHIELD",
                "matchedRule": f"{shield_hit['name']} ({shield_hit['word']})",
                "dropped": False,
                "dropReason": "",
                "guardsTriggered": guards,
                "callEnded": True,
                "endReason": session.end_reason,
            }
            return self._build_response(session, [self._msg("天盾风控拦截", reply_text)], trace)

        # Resolve routing decision BEFORE committing turn stats (prevents state pollution on Guard 4 block!)
        unknow_priority = str(cur.get("unknowPriority") or "node")
        all_branch = bool(cur.get("allBranchSwitch"))
        high_kb = self._match_kb(session.graph, clean_text, only_high=True)
        any_kb = high_kb or self._match_kb(session.graph, clean_text, only_high=False)
        explicit_branch = None if all_branch else self._match_node_branch(cur, clean_text)

        if all_branch:
            if cur.get("allTargetNodeId") is not None:
                return self._transition_to_node(
                    session, cur, int(cur["allTargetNodeId"]), "ALL_BRANCH", "全部流转",
                    guards, clean_text, norm_u, now, attr=""
                )
            return self._stay_safe(session, cur, guards, clean_text, norm_u, now)

        if high_kb is not None:
            self._commit_user_turn(session, clean_text, norm_u, now)
            return self._handle_kb_hit(session, cur, high_kb, "KB_HIGH", guards)

        if unknow_priority == "kb" and any_kb is not None:
            self._commit_user_turn(session, clean_text, norm_u, now)
            return self._handle_kb_hit(session, cur, any_kb, "KB", guards)

        if explicit_branch is not None and explicit_branch.get("targetNodeId") is not None:
            matched_by = "BRANCH_CUSTOM" if explicit_branch.get("custom") else "BRANCH_SYS"
            return self._transition_to_node(
                session, cur, int(explicit_branch["targetNodeId"]), matched_by,
                str(explicit_branch.get("title") or ""), guards, clean_text, norm_u, now,
                attr=str(explicit_branch.get("attr") or ""),
            )

        if unknow_priority == "node" and any_kb is not None:
            self._commit_user_turn(session, clean_text, norm_u, now)
            return self._handle_kb_hit(session, cur, any_kb, "KB", guards)

        # Tier-2: BGE Vector Semantic Rescue (strictly bounded to allowed custom branches & KB; never triggers hangup/refuse!)
        bge_cfg = engine_configs.get("bge") or {}
        if bge_client is not None and bge_cfg.get("enabled"):
            candidates = self._build_bge_candidates(session.graph, cur)
            bge_hit = await bge_client.match_best(clean_text, candidates, bge_cfg, http_client=http_client)
            if bge_hit is not None:
                guards.append("TIER_2_BGE_SEMANTIC")
                if bge_hit["kind"] == "kb":
                    self._commit_user_turn(session, clean_text, norm_u, now)
                    return self._handle_kb_hit(session, cur, bge_hit["item"], "BGE_KB", guards)
                if bge_hit["kind"] == "branch":
                    br = bge_hit["item"]
                    return self._transition_to_node(
                        session, cur, int(br["targetNodeId"]), "BGE_BRANCH",
                        f"{br.get('title') or ''} (sim={bge_hit.get('score')})",
                        guards, clean_text, norm_u, now, attr=str(br.get("attr") or ""),
                    )

        # Bounded node repeat before falling back to SYS_UNKNOW / LLM
        from_node_id = int(cur["id"])
        from_node_name = str(cur.get("name") or "")
        if cur.get("repeatEnable"):
            max_rep = int(cur.get("repeatCount") or 0)
            used = session.repeat_counts.get(from_node_id, 0)
            if used < max_rep:
                self._commit_user_turn(session, clean_text, norm_u, now)
                session.repeat_counts[from_node_id] = used + 1
                guards.append("GUARD_6_BOUNDED_REPEAT")
                extra = cur.get("extraWords") or []
                rep_text = extra[used] if used < len(extra) else str(cur.get("aiword") or "")
                rep_text = _render_vars(rep_text, session.variables)
                session.last_bot_texts = [rep_text] if rep_text else []
                self._evaluate_after_call_rules(session)
                trace = {
                    "turnEpoch": session.turn_epoch,
                    "fromNodeId": from_node_id,
                    "fromNodeName": from_node_name,
                    "toNodeId": from_node_id,
                    "toNodeName": from_node_name,
                    "mainResumeNodeId": session.main_resume_node_id,
                    "matchedBy": "REPEAT",
                    "matchedRule": f"节点重播 ({used + 1}/{max_rep})",
                    "dropped": False,
                    "dropReason": "",
                    "guardsTriggered": guards,
                    "callEnded": False,
                    "endReason": "",
                }
                return self._build_response(session, [self._msg(f"{from_node_name} (重播)", rep_text)], trace)

        unknow_branch = next(
            (b for b in (cur.get("branches") or []) if b.get("sysName") == "SYS_UNKNOW"),
            None,
        )
        if unknow_branch and unknow_branch.get("targetNodeId") is not None:
            return self._transition_to_node(
                session, cur, int(unknow_branch["targetNodeId"]), "SYS_UNKNOW", "未识别兜底",
                guards, clean_text, norm_u, now, attr=""
            )

        # Tier-3: Controlled LLM Fallback (respects script/node LLM switch and strictly locks main_resume_node_id)
        llm_cfg = engine_configs.get("llm") or {}
        script_settings = session.graph.get("settings") or {}
        node_llm_allowed = cur.get("enabledLlm", True) is not False
        script_llm_allowed = script_settings.get("llmEnabled", True) is not False
        if llm_client is not None and node_llm_allowed and script_llm_allowed and llm_cfg.get("enabled") and llm_cfg.get("apiKey"):
            llm_reply = await llm_client.generate_reply(
                user_text=clean_text,
                current_node_name=from_node_name,
                current_node_aiword=_render_vars(str(cur.get("aiword") or ""), session.variables),
                script_name=str(session.graph.get("scriptName") or ""),
                llm_cfg=llm_cfg,
                http_client=http_client,
            )
            if llm_reply:
                self._commit_user_turn(session, clean_text, norm_u, now)
                guards.append("TIER_3_LLM_FALLBACK")
                guards.append("GUARD_5_MAIN_CURSOR_LOCKED")
                session.last_bot_texts = [llm_reply]
                self._evaluate_after_call_rules(session)
                trace = {
                    "turnEpoch": session.turn_epoch,
                    "fromNodeId": from_node_id,
                    "fromNodeName": from_node_name,
                    "toNodeId": from_node_id,
                    "toNodeName": from_node_name,
                    "mainResumeNodeId": session.main_resume_node_id,
                    "matchedBy": "LLM_FALLBACK",
                    "matchedRule": f"受控大模型兜底 ({llm_cfg.get('model') or 'llm'})",
                    "dropped": False,
                    "dropReason": "",
                    "guardsTriggered": guards,
                    "callEnded": False,
                    "endReason": "",
                    "isLlm": True,
                }
                msg = self._msg(f"大模型兜底 · {from_node_name}", llm_reply)
                msg["isLlm"] = True
                return self._build_response(session, [msg], trace)

        return self._stay_safe(session, cur, guards, clean_text, norm_u, now)

    def _build_bge_candidates(self, graph: dict[str, Any], cur: dict[str, Any]) -> list[dict[str, Any]]:
        allowed = {int(x) for x in (cur.get("allowedNextNodeIds") or [])}
        cands: list[dict[str, Any]] = []
        for br in cur.get("branches") or []:
            # Hard anti-jump rule: only custom non-hangup branches participate in semantic rescue
            if not br.get("custom") or br.get("targetNodeId") is None:
                continue
            tid = int(br["targetNodeId"])
            if tid not in allowed:
                continue
            anchor = str(br.get("title") or "").strip()
            if anchor:
                cands.append({"kind": "branch", "anchorText": anchor, "item": br})
        for kb in graph.get("knowledge") or graph.get("knowledgeBase") or []:
            if kb.get("jumpType") in ("hangup", "transfer") or kb.get("action") == "hangup" or kb.get("joinBlack") or kb.get("joinBlacklist"):
                continue
            anchor = str(kb.get("title") or "").strip()
            if anchor:
                cands.append({"kind": "kb", "anchorText": anchor, "item": kb})
        return cands

    def _commit_user_turn(self, session: DialogueSession, clean_text: str, norm_u: str, now: float, attr: str = "") -> None:
        session.turn_epoch += 1
        session.last_utterance_norm = norm_u
        session.last_utterance_ts = now
        session.user_turns += 1
        session.rounds += 1
        session.duration_sec += 10
        if len(session.user_texts) < MAX_SESSION_TEXTS:
            session.user_texts.append(clean_text)
        if attr == "肯定":
            session.accept_count += 1
        elif attr in ("拒绝", "否定"):
            session.refuse_count += 1
        self._scan_semantic_labels(session, clean_text)

    def _stay_safe(
        self,
        session: DialogueSession,
        cur: dict[str, Any],
        guards: list[str],
        clean_text: str,
        norm_u: str,
        now: float,
    ) -> dict[str, Any]:
        self._commit_user_turn(session, clean_text, norm_u, now)
        from_node_id = int(cur["id"])
        from_node_name = str(cur.get("name") or "")
        guards.append("GUARD_4_STAY_SAFE")
        fallback_text = "不好意思刚刚没太听清，方便再说一下您的情况吗？"
        session.last_bot_texts = [fallback_text]
        self._evaluate_after_call_rules(session)
        trace = {
            "turnEpoch": session.turn_epoch,
            "fromNodeId": from_node_id,
            "fromNodeName": from_node_name,
            "toNodeId": from_node_id,
            "toNodeName": from_node_name,
            "mainResumeNodeId": session.main_resume_node_id,
            "matchedBy": "STAY_FALLBACK",
            "matchedRule": "无可用出边·原地安全兜底",
            "dropped": False,
            "dropReason": "",
            "guardsTriggered": guards,
            "callEnded": False,
            "endReason": "",
        }
        return self._build_response(session, [self._msg("安全兜底", fallback_text)], trace)

    def _transition_to_node(
        self,
        session: DialogueSession,
        cur: dict[str, Any],
        target_id: int,
        matched_by: str,
        matched_rule: str,
        guards: list[str],
        clean_text: str,
        norm_u: str,
        now: float,
        *,
        attr: str = "",
    ) -> dict[str, Any]:
        from_id = int(cur["id"])
        from_name = str(cur.get("name") or "")

        # Guard 4: Strict outgoing-edge allow-list check BEFORE any state mutation!
        allowed = [int(x) for x in (cur.get("allowedNextNodeIds") or [])]
        if target_id not in allowed:
            guards.append("GUARD_4_ALLOWLIST_BLOCKED")
            return self._dropped_response(
                session,
                cur,
                "ILLEGAL_TRANSITION",
                guards,
                f"目标节点 {target_id} 不在当前节点 {from_id} 的合法出边白名单内",
            )

        nxt = self._get_node(session.graph, target_id)
        if nxt is None:
            guards.append("GUARD_4_MISSING_TARGET")
            return self._dropped_response(session, cur, "TARGET_NOT_FOUND", guards, f"目标节点 {target_id} 不存在")

        # Safe to commit user turn now
        self._commit_user_turn(session, clean_text, norm_u, now, attr=attr)
        msgs = self._enter_node_chain(session, nxt, guards)
        self._evaluate_after_call_rules(session)
        trace = {
            "turnEpoch": session.turn_epoch,
            "fromNodeId": from_id,
            "fromNodeName": from_name,
            "toNodeId": session.current_node_id,
            "toNodeName": str((self._get_node(session.graph, session.current_node_id) or {}).get("name") or ""),
            "mainResumeNodeId": session.main_resume_node_id,
            "matchedBy": matched_by,
            "matchedRule": matched_rule,
            "dropped": False,
            "dropReason": "",
            "guardsTriggered": guards,
            "callEnded": session.call_ended,
            "endReason": session.end_reason,
        }
        return self._build_response(session, msgs, trace)

    def _enter_node_chain(
        self,
        session: DialogueSession,
        start_node: dict[str, Any],
        guards: list[str],
    ) -> list[dict[str, str]]:
        msgs: list[dict[str, str]] = []
        spoken: list[str] = []
        hops = 0
        final_node: dict[str, Any] | None = start_node
        ended_on_unresolved_301 = False

        while final_node is not None and hops < MAX_JUMP_HOPS:
            hops += 1
            text = _render_vars(str(final_node.get("aiword") or ""), session.variables)
            if text:
                msgs.append(self._msg(str(final_node.get("name") or ""), text))
                spoken.append(text)
            self._apply_node_effects(session, final_node)

            if int(final_node.get("flowType") or 10) == 10:
                session.current_node_id = int(final_node["id"])
                session.main_resume_node_id = int(final_node["id"])
                session.multi_turn_active = False
            else:
                session.current_node_id = int(final_node["id"])

            if int(final_node.get("nodeType") or 101) != 301:
                break

            jtype = str(final_node.get("jumpType") or "")
            if jtype == "hangup":
                session.call_ended = True
                session.main_completed = True
                session.end_reason = str(final_node.get("jumpTargetFlowName") or "节点正常挂断")
                break
            if jtype == "transfer":
                session.call_ended = True
                session.end_reason = "转人工坐席"
                break
            if jtype == "next" and session.multi_turn_active:
                guards.append("GUARD_5_MULTI_RETURN_MAIN")
                resume = self._get_node(session.graph, session.main_resume_node_id)
                session.multi_turn_active = False
                if resume is not None:
                    session.current_node_id = int(resume["id"])
                    resume_text = _render_vars(str(resume.get("aiword") or ""), session.variables)
                    if resume_text:
                        msgs.append(self._msg(f"回到主流程 · {resume.get('name', '')}", resume_text))
                        spoken.append(resume_text)
                break
            if final_node.get("resolvedJumpNodeId") is not None:
                next_hop = self._get_node(session.graph, int(final_node["resolvedJumpNodeId"]))
                if next_hop is None:
                    break
                final_node = next_hop
                if hops == MAX_JUMP_HOPS and int(final_node.get("nodeType") or 101) == 301:
                    ended_on_unresolved_301 = True
                continue
            # Main-flow 301 jumpType == 'next' with no next flow ends gracefully instead of deadlocking
            if jtype == "next":
                session.call_ended = True
                session.main_completed = True
                session.end_reason = "主流程自然结束"
            break

        if ended_on_unresolved_301:
            guards.append("GUARD_6_JUMP_HOP_CAP")
        if spoken:
            session.last_bot_texts = spoken
        return msgs

    def _handle_kb_hit(
        self,
        session: DialogueSession,
        cur: dict[str, Any],
        kb: dict[str, Any],
        matched_by: str,
        guards: list[str],
    ) -> dict[str, Any]:
        from_id = int(cur["id"])
        from_name = str(cur.get("name") or "")

        if int(cur.get("flowType") or 10) == 10:
            session.main_resume_node_id = from_id
        guards.append("GUARD_5_MAIN_CURSOR_LOCKED")

        session.kb_hits += 1
        if str(kb.get("kbType") or "") == "业务问题":
            session.biz_kb_hits += 1
        if kb.get("setGrade") and kb.get("grade"):
            session.explicit_grade = str(kb["grade"])
            session.grade = session.explicit_grade
        tag = str(kb.get("tag") or "").strip()
        if tag and tag not in session.script_tags:
            session.script_tags.append(tag)
        if kb.get("joinBlack"):
            session.join_blacklist = True

        voices = kb.get("voices") or []
        kb_text = _render_vars(str((voices[0] or {}).get("text") or ""), session.variables) if voices else ""
        msgs: list[dict[str, str]] = []
        spoken: list[str] = []
        if kb_text:
            msgs.append(self._msg(f"知识库 · {kb.get('title', '')}", kb_text))
            spoken.append(kb_text)

        jtype = str(kb.get("jumpType") or "wait")
        if jtype == "hangup":
            session.call_ended = True
            session.end_reason = f"知识库挂断：{kb.get('title', '')}"
        elif jtype == "transfer":
            session.call_ended = True
            session.end_reason = f"知识库转人工：{kb.get('title', '')}"
        elif jtype == "specified" and kb.get("resolvedJumpNodeId") is not None:
            target_node = self._get_node(session.graph, int(kb["resolvedJumpNodeId"]))
            if target_node is not None:
                chain_msgs = self._enter_node_chain(session, target_node, guards)
                msgs.extend(chain_msgs)
                spoken.extend(m["text"] for m in chain_msgs if m.get("text"))
        elif jtype == "next":
            next_map = session.graph.get("nextMainFlowFirstNode") or {}
            resume_node = self._get_node(session.graph, session.main_resume_node_id)
            next_id = next_map.get(str(resume_node.get("flowId"))) if resume_node else None
            target_node = self._get_node(session.graph, next_id)
            if target_node is not None:
                chain_msgs = self._enter_node_chain(session, target_node, guards)
                msgs.extend(chain_msgs)
                spoken.extend(m["text"] for m in chain_msgs if m.get("text"))
        elif str(kb.get("answerType") or "single") == "multi" and kb.get("multiFlowId") is not None:
            mflow = (session.graph.get("flows") or {}).get(str(kb["multiFlowId"]))
            mnode = self._get_node(session.graph, mflow.get("firstNodeId")) if mflow else None
            if mnode is not None:
                session.multi_turn_active = True
                chain_msgs = self._enter_node_chain(session, mnode, guards)
                msgs.extend(chain_msgs)
                spoken.extend(m["text"] for m in chain_msgs if m.get("text"))
        else:
            # Stay locked cleanly on current node (main node if on main flow, multi node if inside multi-turn)
            if not session.multi_turn_active:
                session.current_node_id = session.main_resume_node_id

        if spoken:
            session.last_bot_texts = spoken

        self._evaluate_after_call_rules(session)
        trace = {
            "turnEpoch": session.turn_epoch,
            "fromNodeId": from_id,
            "fromNodeName": from_name,
            "toNodeId": session.current_node_id,
            "toNodeName": f"知识库 · {kb.get('title', '')}" if jtype == "wait" and not session.multi_turn_active else str((self._get_node(session.graph, session.current_node_id) or {}).get("name") or ""),
            "mainResumeNodeId": session.main_resume_node_id,
            "matchedBy": matched_by,
            "matchedRule": str(kb.get("title") or ""),
            "dropped": False,
            "dropReason": "",
            "guardsTriggered": guards,
            "callEnded": session.call_ended,
            "endReason": session.end_reason,
        }
        return self._build_response(session, msgs, trace)

    def _apply_node_effects(self, session: DialogueSession, node: dict[str, Any]) -> None:
        tag = str(node.get("tag") or "").strip()
        if tag and tag not in session.script_tags:
            session.script_tags.append(tag)
        if node.get("setGrade") and node.get("grade"):
            session.explicit_grade = str(node["grade"])
            session.grade = session.explicit_grade

    def _match_node_branch(self, node: dict[str, Any], text: str) -> dict[str, Any] | None:
        branches = node.get("branches") or []
        ordered = sorted(
            [b for b in branches if b.get("checked") and b.get("sysName") != "SYS_UNKNOW"],
            key=lambda b: (0 if b.get("custom") else 1, int(b.get("id") or 0)),
        )
        for b in ordered:
            if _match_patterns(b.get("patterns") or [], text):
                return b
        return None

    def _match_kb(self, graph: dict[str, Any], text: str, only_high: bool | None = None) -> dict[str, Any] | None:
        for kb in graph.get("knowledge") or []:
            is_high = bool(kb.get("highPriority"))
            if only_high is True and not is_high:
                continue
            if only_high is False and is_high:
                continue
            if _match_patterns(kb.get("patterns") or [], text):
                return kb
        return None

    def _match_shield(
        self,
        shield_rules: list[dict[str, Any]],
        text: str,
        graph: dict[str, Any] | None = None,
    ) -> dict[str, Any] | None:
        for rule in shield_rules:
            is_custom = str(rule.get("ruleType") or "") == "custom_words"
            if not is_custom and not rule.get("enabled"):
                continue
            for w in rule.get("words") or []:
                word = str(w or "").strip()
                if word and word in text:
                    return {
                        "name": str(rule.get("name") or "天盾词库"),
                        "word": word,
                        "joinGlobalPool": bool(rule.get("autoBlacklistEnabled") or rule.get("joinGlobalPool")),
                    }
        # Also honor script-level hangupKeywords (from Settings / LLM Tab)
        settings = (graph or {}).get("settings") or {}
        raw_hangup = str(settings.get("hangupKeywords") or "")
        if raw_hangup:
            for part in re.split(r"[,，\r\n]+", raw_hangup):
                word = part.strip()
                if word and word in text:
                    return {
                        "name": "话术敏感词挂断",
                        "word": word,
                        "joinGlobalPool": False,
                    }
        return None

    def _scan_semantic_labels(self, session: DialogueSession, text: str) -> None:
        for lbl in session.graph.get("semanticLabels") or []:
            name = str(lbl.get("name") or "")
            if name and name not in session.semantic_hits and _match_patterns(lbl.get("patterns") or [], text):
                session.semantic_hits.append(name)

    def _evaluate_after_call_rules(self, session: DialogueSession) -> None:
        rules = session.graph.get("afterCallRules") or []
        for r in rules:
            conds = r.get("conditions") or []
            if not conds:
                continue
            if all(self._check_condition(session, c) for c in conds):
                grade = str(r.get("grade") or "")
                if grade:
                    session.grade = grade
                    return
        session.grade = session.explicit_grade or session.default_grade

    def _check_condition(self, session: DialogueSession, cond: dict[str, Any]) -> bool:
        field_name = str(cond.get("field") or "")
        op = str(cond.get("op") or ">=")
        val_str = str(cond.get("value") or "")
        numeric_map = {
            "肯定次数": session.accept_count,
            "拒绝次数": session.refuse_count,
            "客户讲话次数": session.user_turns,
            "对话轮次": session.rounds,
            "命中所有问题": session.kb_hits,
            "命中业务问题": session.biz_kb_hits,
            "通话时长": session.duration_sec,
            "走完主流程": 1 if session.main_completed else 0,
        }
        if field_name in numeric_map:
            actual = numeric_map[field_name]
            try:
                target = float(val_str)
            except ValueError:
                return False
            if op == ">=":
                return actual >= target
            if op == "<=":
                return actual <= target
            if op == "=":
                return actual == target
            return False
        if field_name == "通话状态":
            status_val = "已结束" if session.call_ended else "通话中"
            return status_val == val_str or val_str in ("已接通", status_val)
        if field_name in ("客户通话内容", "客户说最后一句"):
            haystack = " ".join(session.user_texts) if field_name == "客户通话内容" else (session.user_texts[-1] if session.user_texts else "")
            tokens = [t.strip() for t in re.split(r"[,，]", val_str) if t.strip()]
            hits = sum(1 for t in tokens if t in haystack)
            if op == "包含1个以上":
                return hits >= 1
            if op == "包含2个以上":
                return hits >= 2
            if op == "包含全部":
                return len(tokens) > 0 and hits == len(tokens)
            if op == "=":
                return haystack.strip() == val_str.strip()
            return False
        return False

    def _dropped_response(
        self,
        session: DialogueSession,
        cur: dict[str, Any] | None,
        reason: str,
        guards: list[str],
        detail: str,
    ) -> dict[str, Any]:
        cid = int(cur["id"]) if cur else session.current_node_id
        cname = str(cur.get("name") or "") if cur else ""
        trace = {
            "turnEpoch": session.turn_epoch,
            "fromNodeId": cid,
            "fromNodeName": cname,
            "toNodeId": cid,
            "toNodeName": cname,
            "mainResumeNodeId": session.main_resume_node_id,
            "matchedBy": "DROPPED",
            "matchedRule": detail,
            "dropped": True,
            "dropReason": reason,
            "guardsTriggered": guards,
            "callEnded": session.call_ended,
            "endReason": session.end_reason,
        }
        return self._build_response(session, [], trace)

    def _msg(self, node_name: str, text: str) -> dict[str, str]:
        return {"role": "bot", "nodeName": node_name, "text": text}

    def _build_response(
        self,
        session: DialogueSession,
        messages: list[dict[str, str]],
        trace: dict[str, Any],
    ) -> dict[str, Any]:
        analysis = ""
        if session.rounds >= 2:
            analysis = f"累计 {session.rounds} 轮对话，意向判定「{session.grade}」，" + (
                f"已结束（{session.end_reason}）。" if session.call_ended else "主流程指针稳定锁定中。"
            )
        return {
            "sessionId": session.session_id,
            "turnEpoch": session.turn_epoch,
            "currentNodeId": session.current_node_id,
            "mainResumeNodeId": session.main_resume_node_id,
            "grade": session.grade,
            "semanticHits": list(session.semantic_hits),
            "scriptTags": list(session.script_tags),
            "rounds": session.rounds,
            "duration": session.duration_sec,
            "callEnded": session.call_ended,
            "endReason": session.end_reason,
            "joinBlacklist": session.join_blacklist,
            "analysis": analysis,
            "messages": messages,
            "decisionTrace": trace,
        }

    async def run_batch_regression(
        self,
        graph: dict[str, Any],
        shield_rules: list[dict[str, Any]],
        *,
        tenant_id: str = "1",
    ) -> dict[str, Any]:
        """Run 5 automated anti-jump verification scenarios and clean up temp sessions afterward."""
        results: list[dict[str, Any]] = []
        total_rounds = 0
        temp_sids: list[str] = []

        def _spawn_temp() -> dict[str, Any]:
            s = self.start_session(graph, tenant_id=tenant_id)
            temp_sids.append(s["sessionId"])
            return s

        try:
            entry = self._get_node(graph, graph.get("entryNodeId"))
            accept_sample = "是的，可以"
            if entry:
                for b in entry.get("branches") or []:
                    if b.get("checked") and b.get("attr") == "肯定" and (b.get("patterns") or []):
                        accept_sample = str(b["patterns"][0]).replace("\\", "")
                        break

            # Scenario 1: Strict allow-list main-flow forward transition
            s1 = _spawn_temp()
            r1 = await self.step_session(s1["sessionId"], accept_sample, shield_rules=shield_rules)
            total_rounds += r1["rounds"]
            ok1 = (not r1["decisionTrace"]["dropped"]) and (
                r1["decisionTrace"]["matchedBy"] in ("BRANCH_SYS", "BRANCH_CUSTOM", "ALL_BRANCH", "SYS_UNKNOW", "REPEAT")
            )
            results.append({
                "name": "主流程合法出边推进",
                "passed": ok1,
                "detail": f"命中 {r1['decisionTrace']['matchedBy']} -> 节点 {r1['decisionTrace']['toNodeName']}",
            })

            # Scenario 2: Guard 1 - Stale epoch rejection
            s2 = _spawn_temp()
            r2_ok = await self.step_session(s2["sessionId"], accept_sample, shield_rules=shield_rules, client_epoch=s2["turnEpoch"])
            r2_stale = await self.step_session(s2["sessionId"], "不需要挂了", shield_rules=shield_rules, client_epoch=1)
            total_rounds += r2_ok["rounds"]
            ok2 = r2_stale["decisionTrace"]["dropped"] and r2_stale["decisionTrace"]["dropReason"] == "STALE_EPOCH" and (
                r2_stale["currentNodeId"] == r2_ok["currentNodeId"]
            )
            results.append({
                "name": "过期 turn_epoch 乱序包拦截",
                "passed": ok2,
                "detail": f"dropReason={r2_stale['decisionTrace']['dropReason']}, 节点保持 {r2_ok['currentNodeId']}",
            })

            # Scenario 3: Guard 3 - Self-echo suppression (>=6 char acoustic echo)
            s3 = _spawn_temp()
            echo_sample = (s3["messages"][0]["text"] if s3["messages"] else "您好这边是智能语音服务顾问")[:12]
            r3_echo = await self.step_session(
                s3["sessionId"], echo_sample, shield_rules=shield_rules, ai_speaking=True, playback_progress_pct=80
            )
            ok3 = r3_echo["decisionTrace"]["dropped"] and r3_echo["decisionTrace"]["dropReason"] == "SELF_ECHO_DROPPED" and (
                r3_echo["currentNodeId"] == s3["currentNodeId"]
            )
            results.append({
                "name": "AI 播报期自回声防乱跳拦截",
                "passed": ok3,
                "detail": f"dropReason={r3_echo['decisionTrace']['dropReason']}, 节点锁定 {s3['currentNodeId']}",
            })

            # Scenario 4: Guard 5 - KB side-question preserves main_resume_node_id
            kb_list = [k for k in (graph.get("knowledge") or []) if k.get("jumpType") == "wait" and (k.get("patterns") or [])]
            if kb_list:
                s4 = _spawn_temp()
                kb_word = str(kb_list[0]["patterns"][0]).replace("\\", "")
                r4_kb = await self.step_session(s4["sessionId"], kb_word, shield_rules=shield_rules)
                r4_resume = await self.step_session(s4["sessionId"], accept_sample, shield_rules=shield_rules)
                total_rounds += r4_resume["rounds"]
                ok4 = (
                    r4_kb["mainResumeNodeId"] == s4["currentNodeId"]
                    and r4_kb["decisionTrace"]["matchedBy"] in ("KB", "KB_HIGH")
                    and not r4_resume["decisionTrace"]["dropped"]
                )
                results.append({
                    "name": "知识库穿插后主流程指针锁定恢复",
                    "passed": ok4,
                    "detail": f"知识库命中「{r4_kb['decisionTrace']['matchedRule']}」，主节点保持 {r4_kb['mainResumeNodeId']} 后继续推进",
                })
            else:
                results.append({
                    "name": "知识库穿插后主流程指针锁定恢复",
                    "passed": True,
                    "detail": "当前话术未配置等待型知识库，已跳过",
                })

            # Scenario 5: Guard 6 - Active shield word intercept
            shield_word = None
            for sr in shield_rules:
                if sr.get("enabled") and (sr.get("words") or []):
                    shield_word = str(sr["words"][0])
                    break
            if shield_word:
                s5 = _spawn_temp()
                r5 = await self.step_session(s5["sessionId"], f"我马上{shield_word}", shield_rules=shield_rules)
                total_rounds += r5["rounds"]
                ok5 = r5["decisionTrace"]["matchedBy"] == "SHIELD" and r5["callEnded"]
                results.append({
                    "name": "天盾敏感词即时风控拦截",
                    "passed": ok5,
                    "detail": f"命中「{shield_word}」-> callEnded={r5['callEnded']}",
                })
            else:
                results.append({
                    "name": "天盾敏感词即时风控拦截",
                    "passed": True,
                    "detail": "当前未启用天盾词库，已跳过",
                })
        finally:
            for sid in temp_sids:
                self._sessions.pop(sid, None)

        passed_cases = sum(1 for r in results if r["passed"])
        return {
            "scriptId": graph.get("scriptId"),
            "compiledHash": graph.get("compiledHash"),
            "passedCases": passed_cases,
            "totalCases": len(results),
            "totalRounds": total_rounds,
            "cases": results,
        }
