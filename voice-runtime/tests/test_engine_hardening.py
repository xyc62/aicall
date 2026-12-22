"""Regression tests for Part-1 Dialogue Engine Anti-Jump Hardening (7 items)."""
from __future__ import annotations

import asyncio
import copy
import sys
from pathlib import Path
from typing import Any

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

from app.call_executor import GUARD_DEFAULTS
from app.dialogue_engine import (
    UNKNOWN_FALLBACKS,
    UNKNOWN_FALLBACK_EXCEED,
    UNKNOWN_FALLBACK_MAX,
    DialogueEngine,
    LLM_FALLBACK_MAX,
)
from test_anti_jump_engine import _sample_compiled_graph
from test_call_guards import Rig


class _FakeBgeClient:
    def __init__(self, score: float = 0.92, candidate_idx: int = 0) -> None:
        self.score = score
        self.candidate_idx = candidate_idx
        self.calls: list[tuple[str, list[dict[str, Any]]]] = []

    async def match_best(
        self,
        query: str,
        candidates: list[dict[str, Any]],
        cfg: dict[str, Any],
        http_client=None,
    ) -> dict[str, Any] | None:
        self.calls.append((query, list(candidates)))
        if not candidates:
            return None
        chosen = candidates[min(self.candidate_idx, len(candidates) - 1)]
        return {
            "kind": chosen["kind"],
            "item": chosen["item"],
            "score": self.score,
        }


class _FakeLlmClient:
    def __init__(self, reply: str = "好的，我先为您简短说明一下，咱们继续核对您的需求。") -> None:
        self.reply = reply
        self.calls: list[dict[str, Any]] = []

    async def generate_reply(
        self,
        *,
        user_text: str,
        current_node_name: str,
        current_node_aiword: str,
        script_name: str,
        llm_cfg: dict[str, Any],
        history: list[dict[str, str]] | None = None,
        http_client=None,
    ) -> str | None:
        self.calls.append(
            {
                "user_text": user_text,
                "current_node_name": current_node_name,
                "history": list(history or []),
            }
        )
        return self.reply


def test_item1_call_executor_epoch_and_utterance_id_guards(monkeypatch: pytest.MonkeyPatch) -> None:
    async def _run() -> None:
        rig = Rig(monkeypatch)
        call_uuid = await rig.answer("call-epoch-01")
        try:
            epoch0 = rig.executor.current_turn_epoch(call_uuid)
            assert epoch0 is not None and epoch0 >= 1

            # Normal turn advances turn_epoch
            r1 = await rig.executor.control_call(
                call_uuid,
                "customer_say",
                "对的，高三",
                record_customer_tts=False,
                client_epoch=epoch0,
                utterance_id="utt-001",
            )
            assert r1["ok"] is True
            assert (r1["engineResult"]["decisionTrace"] or {}).get("dropped") is False
            epoch1 = rig.executor.current_turn_epoch(call_uuid)
            assert epoch1 is not None and epoch1 > epoch0

            # Stale client_epoch is dropped by Guard 1
            r_stale = await rig.executor.control_call(
                call_uuid,
                "customer_say",
                "挂了吧",
                record_customer_tts=False,
                client_epoch=epoch0,
                utterance_id="utt-002",
            )
            assert (r_stale["engineResult"]["decisionTrace"] or {}).get("dropped") is True
            assert (r_stale["engineResult"]["decisionTrace"] or {}).get("dropReason") == "STALE_EPOCH"

            # Duplicate utterance_id is dropped by Guard 2
            r_dup = await rig.executor.control_call(
                call_uuid,
                "customer_say",
                "可以了解一下",
                record_customer_tts=False,
                client_epoch=epoch1,
                utterance_id="utt-001",
            )
            assert (r_dup["engineResult"]["decisionTrace"] or {}).get("dropped") is True
            assert (r_dup["engineResult"]["decisionTrace"] or {}).get("dropReason") == "DUPLICATE_UTTERANCE"
        finally:
            await rig.executor.control_call(call_uuid, "hangup")

    asyncio.run(_run())


def test_item2_kb_negation_filter_and_longest_match_ranking() -> None:
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())
    graph["knowledge"] = [
        {
            "id": 601,
            "title": "发票",
            "ask": "",
            "highPriority": True,
            "patterns": ["发票"],
            "answerType": "single",
            "jumpType": "wait",
            "followMain": False,
            "voices": [{"text": "我们支持开具电子发票。"}],
        },
        {
            "id": 602,
            "title": "不需要发票",
            "ask": "",
            "highPriority": True,
            "patterns": ["不需要发票"],
            "answerType": "single",
            "jumpType": "wait",
            "followMain": False,
            "voices": [{"text": "好的，明白您不需要发票。"}],
        },
        {
            "id": 603,
            "title": "学费咨询",
            "ask": "",
            "highPriority": True,
            "patterns": ["学费"],
            "answerType": "single",
            "jumpType": "wait",
            "followMain": False,
            "voices": [{"text": "基础班1980元起。"}],
        },
    ]
    # Add two overlapping custom branches on node 1 to verify longest-match ranking
    node1 = graph["nodes"]["1"]
    node1["branches"].insert(
        0,
        {
            "id": 9101,
            "title": "退费短词",
            "sysName": "",
            "attr": "自定义",
            "checked": True,
            "custom": True,
            "patterns": ["退费"],
            "targetNodeId": 2,
        },
    )
    node1["branches"].insert(
        1,
        {
            "id": 9102,
            "title": "退费流程长词",
            "sysName": "",
            "attr": "自定义",
            "checked": True,
            "custom": True,
            "patterns": ["退费流程"],
            "targetNodeId": 3,
        },
    )

    # 1) Negated KB keyword "我不想了解学费" should NOT trigger KB 603 ("学费")
    s1 = engine.start_session(graph, tenant_id="1")
    r_neg = asyncio.run(engine.step_session(s1["sessionId"], "我不想了解学费", shield_rules=[]))
    assert r_neg["decisionTrace"]["matchedBy"] != "KB_HIGH"

    # 2) Longest-match KB: "我不需要发票" hits 602 ("不需要发票") over 601 ("发票")
    s2 = engine.start_session(graph, tenant_id="1")
    r_long_kb = asyncio.run(engine.step_session(s2["sessionId"], "我不需要发票", shield_rules=[]))
    assert r_long_kb["decisionTrace"]["matchedBy"] == "KB_HIGH"
    assert r_long_kb["decisionTrace"]["matchedRule"] == "不需要发票"

    # 3) Longest-match custom branch: "退费流程怎么走" hits "退费流程长词" (targetNodeId=3)
    s3 = engine.start_session(graph, tenant_id="1")
    r_long_br = asyncio.run(engine.step_session(s3["sessionId"], "退费流程怎么走", shield_rules=[]))
    assert r_long_br["decisionTrace"]["matchedBy"] == "BRANCH_CUSTOM"
    assert r_long_br["decisionTrace"]["matchedRule"] == "退费流程长词"
    assert r_long_br["currentNodeId"] == 3


def test_item3_kb_follow_main_and_nested_multi_turn_stack() -> None:
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())

    # 1) KB hit with followMain=True appends main-flow resume prompt
    s1 = engine.start_session(graph, tenant_id="1")
    r_kb = asyncio.run(engine.step_session(s1["sessionId"], "学费多少钱", shield_rules=[]))
    assert r_kb["decisionTrace"]["matchedBy"] == "KB_HIGH"
    assert "GUARD_5_KB_FOLLOW_MAIN" in r_kb["decisionTrace"]["guardsTriggered"]
    assert len(r_kb["messages"]) == 2
    assert "高三" in r_kb["messages"][1]["text"]

    # 2) Nested multi-turn stack: main(1) -> outer multi-turn(201) -> inner multi-turn(301) -> return 201 -> return 1
    graph["flows"]["30"] = {
        "id": 30,
        "name": "内层多轮师资",
        "flowType": 20,
        "firstNodeId": 301,
        "nodeIds": [301, 302],
    }
    graph["nodes"]["301"] = {
        "id": 301,
        "name": "内层多轮",
        "tag": "内层多轮",
        "flowId": 30,
        "flowName": "内层多轮师资",
        "flowType": 20,
        "nodeType": 101,
        "aiword": "内层多轮子说明，您清楚了吗？",
        "isBreak": True,
        "breakMode": 1,
        "breakPercent": 0,
        "branches": [
            {
                "id": 3011,
                "title": "明白",
                "sysName": "SYS_ACCEPT",
                "attr": "肯定",
                "checked": True,
                "custom": False,
                "patterns": ["明白了"],
                "targetNodeId": 302,
            }
        ],
        "allowedNextNodeIds": [302],
    }
    graph["nodes"]["302"] = {
        "id": 302,
        "name": "内层结束返回外层",
        "tag": "内层结束",
        "flowId": 30,
        "flowName": "内层多轮师资",
        "flowType": 20,
        "nodeType": 301,
        "aiword": "内层说明完毕。",
        "jumpType": "next",
        "isBreak": False,
        "branches": [],
        "allowedNextNodeIds": [],
    }
    graph["knowledge"].append(
        {
            "id": 503,
            "title": "师资背景多轮",
            "kbType": "业务问题",
            "tag": "师资咨询",
            "highPriority": False,
            "patterns": ["师资背景"],
            "answerType": "multi",
            "multiFlowId": 30,
            "jumpType": "wait",
            "followMain": False,
            "voices": [{"text": "我来给您介绍师资背景。"}],
        }
    )

    s2 = engine.start_session(graph, tenant_id="1")
    # Enter outer multi-turn flow 20 (node 201) via KB 502 ("校区")
    r_outer = asyncio.run(engine.step_session(s2["sessionId"], "你们校区在哪", shield_rules=[]))
    assert r_outer["currentNodeId"] == 201
    # Nested entry into inner multi-turn flow 30 (node 301) via KB 503 ("师资背景")
    r_inner = asyncio.run(engine.step_session(s2["sessionId"], "师资背景怎么样", shield_rules=[]))
    assert r_inner["currentNodeId"] == 301
    # Finish inner -> must return to outer multi-turn 201, NOT jump directly to main 1
    r_ret_outer = asyncio.run(engine.step_session(s2["sessionId"], "明白了", shield_rules=[]))
    assert r_ret_outer["currentNodeId"] == 201
    assert "GUARD_5_MULTI_RETURN_OUTER" in r_ret_outer["decisionTrace"]["guardsTriggered"]
    # Finish outer -> must return to main flow node 1
    r_ret_main = asyncio.run(engine.step_session(s2["sessionId"], "去文三路", shield_rules=[]))
    assert r_ret_main["currentNodeId"] == 1
    assert "GUARD_5_MULTI_RETURN_MAIN" in r_ret_main["decisionTrace"]["guardsTriggered"]


def test_item4_bge_includes_ask_anchors_and_skips_strong_negation() -> None:
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())
    graph["knowledge"][0]["ask"] = "收费标准是什么\n一年要交多少钱"

    bge = _FakeBgeClient(score=0.91, candidate_idx=1)
    cfg = {"bge": {"enabled": True, "threshold": 0.78}}

    # 1) Normal semantic query triggers BGE with ask anchors included
    s1 = engine.start_session(graph, tenant_id="1")
    r1 = asyncio.run(
        engine.step_session(
            s1["sessionId"],
            "大概预算要准备多少",
            shield_rules=[],
            engine_configs=cfg,
            bge_client=bge,
        )
    )
    assert len(bge.calls) == 1
    _, candidates = bge.calls[0]
    assert any("收费标准是什么" in (c.get("anchorText") or "") for c in candidates)
    assert r1["decisionTrace"]["matchedBy"] == "BGE_KB"

    # 2) Strong negation prefix skips BGE semantic rescue completely
    bge_neg = _FakeBgeClient(score=0.95, candidate_idx=0)
    s2 = engine.start_session(graph, tenant_id="1")
    r2 = asyncio.run(
        engine.step_session(
            s2["sessionId"],
            "不需要了解价格情况",
            shield_rules=[],
            engine_configs=cfg,
            bge_client=bge_neg,
        )
    )
    assert len(bge_neg.calls) == 0
    assert r2["decisionTrace"]["matchedBy"] != "BGE_KB"


def test_item5_llm_fallback_receives_history_and_enforces_consecutive_cap() -> None:
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())
    # Disable repeat and SYS_UNKNOW on node 1 so unmatched utterances reach Tier-3 LLM Fallback
    node1 = graph["nodes"]["1"]
    node1["repeatEnable"] = False
    node1["branches"] = [b for b in node1["branches"] if b.get("sysName") != "SYS_UNKNOW"]

    llm = _FakeLlmClient()
    cfg = {"llm": {"enabled": True, "apiKey": "sk-test", "model": "test-llm"}}

    s = engine.start_session(graph, tenant_id="1")
    for idx in range(LLM_FALLBACK_MAX):
        res = asyncio.run(
            engine.step_session(
                s["sessionId"],
                f"今天天气真是奇怪第{idx}句",
                shield_rules=[],
                engine_configs=cfg,
                llm_client=llm,
            )
        )
        assert res["decisionTrace"]["matchedBy"] == "LLM_FALLBACK"

    assert len(llm.calls) == LLM_FALLBACK_MAX
    # Subsequent LLM calls must receive prior conversation history
    assert len(llm.calls[-1]["history"]) >= 2
    assert any(h["role"] == "assistant" for h in llm.calls[-1]["history"])

    # Turn (LLM_FALLBACK_MAX + 1) must NOT invoke LLM again; falls through to _stay_safe
    r_capped = asyncio.run(
        engine.step_session(
            s["sessionId"],
            "又一句完全无关的闲聊内容",
            shield_rules=[],
            engine_configs=cfg,
            llm_client=llm,
        )
    )
    assert len(llm.calls) == LLM_FALLBACK_MAX
    assert "GUARD_4_STAY_SAFE" in r_capped["decisionTrace"]["guardsTriggered"]


def test_llm_fallback_cap_hands_over_to_the_safe_fallback_and_ends_the_call() -> None:
    # The two caps used to clear each other: every safe fallback reset the LLM counter and every LLM turn reset the
    # safe-fallback counter, so LLM x3 -> safe fallback x1 -> LLM x3 ... and a caller who was never understood was
    # never hung up on. After LLM_FALLBACK_MAX the LLM stays off and the safe-fallback counter must reach its own cap
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())
    # Disable repeat and SYS_UNKNOW on node 1 so unmatched utterances reach Tier-3 LLM Fallback
    node1 = graph["nodes"]["1"]
    node1["repeatEnable"] = False
    node1["branches"] = [b for b in node1["branches"] if b.get("sysName") != "SYS_UNKNOW"]

    llm = _FakeLlmClient()
    cfg = {"llm": {"enabled": True, "apiKey": "sk-test", "model": "test-llm"}}
    s = engine.start_session(graph, tenant_id="1")

    def say(text: str) -> dict[str, Any]:
        return asyncio.run(
            engine.step_session(s["sessionId"], text, shield_rules=[], engine_configs=cfg, llm_client=llm)
        )

    # 1) The first LLM_FALLBACK_MAX misses in a row are answered by the LLM
    for idx in range(LLM_FALLBACK_MAX):
        res = say(f"今天天气真是奇怪第{idx}句")
        assert res["decisionTrace"]["matchedBy"] == "LLM_FALLBACK", res["decisionTrace"]
        assert "TIER_3_LLM_FALLBACK" in res["decisionTrace"]["guardsTriggered"]
        assert res["callEnded"] is False
    assert len(llm.calls) == LLM_FALLBACK_MAX

    # 2) From the next miss on it is the safe fallback every time: the LLM is not asked again
    for missed in range(UNKNOWN_FALLBACK_MAX):
        res = say(f"还是完全无关的闲聊内容{missed}")
        trace = res["decisionTrace"]
        assert trace["matchedBy"] == "STAY_FALLBACK", trace
        assert "GUARD_4_STAY_SAFE" in trace["guardsTriggered"]
        assert "TIER_3_LLM_FALLBACK" not in trace["guardsTriggered"]
        assert res["messages"] == [{
            "role": "bot",
            "nodeName": "安全兜底",
            "text": UNKNOWN_FALLBACKS[missed % len(UNKNOWN_FALLBACKS)],
            "presetKey": f"fb_unknown_{missed % len(UNKNOWN_FALLBACKS)}",
            "fallbackKey": "flow_1",
        }]
        assert res["callEnded"] is False
        # The misses keep adding up (1/4, 2/4, 3/4) instead of starting over after an LLM turn
        assert trace["matchedRule"].endswith(f"({missed + 1}/{UNKNOWN_FALLBACK_MAX + 1})"), trace["matchedRule"]
    assert len(llm.calls) == LLM_FALLBACK_MAX

    # 3) The fourth safe fallback in a row wraps the call up
    res = say("最后一句依然完全无关的闲聊内容")
    assert res["decisionTrace"]["matchedBy"] == "STAY_FALLBACK"
    assert res["callEnded"] is True
    assert res["endReason"] == "多次未识别，收尾挂机"
    assert res["messages"][0]["nodeName"] == "未识别超限收尾"
    assert res["messages"][0]["text"] == UNKNOWN_FALLBACK_EXCEED
    assert len(llm.calls) == LLM_FALLBACK_MAX

    # 4) Nothing is answered once the call has ended
    after = say("继续说点什么闲聊内容")
    assert after["decisionTrace"]["dropped"] is True
    assert after["decisionTrace"]["dropReason"] == "CALL_ALREADY_ENDED"
    assert len(llm.calls) == LLM_FALLBACK_MAX


def test_item6_guard_prompt_synthesizes_tts_outside_session_lock(monkeypatch: pytest.MonkeyPatch) -> None:
    async def _run() -> None:
        lock_states: list[bool] = []
        rig_ref: dict[str, Rig] = {}

        async def _synth_check_lock(text: str, cfg: dict, **kwargs) -> bytes:
            rig = rig_ref.get("rig")
            if rig is not None:
                sess = rig.executor._calls.get("call-lock-01")
                if sess is not None and "还在听" in text:
                    lock_states.append(sess.lock.locked())
            return b"\x00\x00" * 1600

        rig = Rig(monkeypatch, synth=_synth_check_lock)
        rig_ref["rig"] = rig
        call_uuid = await rig.answer("call-lock-01")
        try:
            sess = rig.executor._calls[call_uuid]
            cfg = dict(GUARD_DEFAULTS)
            cfg["silencePrompts"] = ["您好，请问还在听吗？"]
            await rig.executor._guard_prompt(sess, cfg, 10.0)
            assert lock_states == [False], f"Expected session.lock unlocked during TTS, got {lock_states}"
            assert len(rig.spoken) >= 1
        finally:
            await rig.executor.control_call(call_uuid, "hangup")

    asyncio.run(_run())


def test_item7_shield_custom_words_are_tenant_scoped() -> None:
    engine = DialogueEngine()
    graph = copy.deepcopy(_sample_compiled_graph())
    shield_rules = [
        {
            "id": 9001,
            "tenantId": 2,
            "ruleType": "custom_words",
            "name": "租户2专属敏感词",
            "enabled": True,
            "words": ["专属暗语"],
        }
    ]

    # Tenant 1 must NOT be intercepted by Tenant 2's custom_words rule
    s_t1 = engine.start_session(graph, tenant_id="1")
    r_t1 = asyncio.run(engine.step_session(s_t1["sessionId"], "这是专属暗语测试", shield_rules=shield_rules))
    assert r_t1["decisionTrace"]["matchedBy"] != "SHIELD"
    assert r_t1["callEnded"] is False

    # Tenant 2 MUST be intercepted by Tenant 2's custom_words rule
    s_t2 = engine.start_session(graph, tenant_id="2")
    r_t2 = asyncio.run(engine.step_session(s_t2["sessionId"], "这是专属暗语测试", shield_rules=shield_rules))
    assert r_t2["decisionTrace"]["matchedBy"] == "SHIELD"
    assert r_t2["callEnded"] is True
