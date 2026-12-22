"""Automated regression tests for all 7 Anti-Jump Dialogue Engine guards."""
from __future__ import annotations

import asyncio
import pytest
from fastapi.testclient import TestClient

from app.dialogue_engine import DialogueEngine
from app.main import INTERNAL_TOKEN, create_app


def _sample_compiled_graph() -> dict:
    return {
        "scriptId": 101,
        "revisionId": 1,
        "versionNo": 1,
        "scriptName": "防乱跳基准话术",
        "compiledHash": "abc12345",
        "entryFlowId": 10,
        "entryNodeId": 1,
        "flows": {
            "10": {"id": 10, "name": "主流程", "flowType": 10, "firstNodeId": 1, "nodeIds": [1, 2, 3, 4]},
            "20": {"id": 20, "name": "多轮校区预约", "flowType": 20, "firstNodeId": 201, "nodeIds": [201, 202]},
        },
        "nodes": {
            "1": {
                "id": 1,
                "name": "开场白",
                "tag": "开场触达",
                "flowId": 10,
                "flowName": "主流程",
                "flowType": 10,
                "nodeType": 101,
                "aiword": "您好，这边是新远通升学规划中心，请问孩子今年是高三吗？",
                "extraWords": ["不好意思刚刚没听清，请问孩子今年是高三还是高二？"],
                "allBranchSwitch": False,
                "unknowPriority": "node",
                "repeatEnable": True,
                "repeatCount": 1,
                "isBreak": True,
                "breakMode": 3,
                "breakPercent": 30,
                "branches": [
                    {"id": 1, "title": "肯定", "sysName": "SYS_ACCEPT", "attr": "肯定", "checked": True, "custom": False, "patterns": ["是的", "高三", "对"], "targetNodeId": 2},
                    {"id": 2, "title": "拒绝", "sysName": "SYS_REFUSE", "attr": "拒绝", "checked": True, "custom": False, "patterns": ["不需要", "不用了"], "targetNodeId": 3},
                    {"id": 3, "title": "未识别", "sysName": "SYS_UNKNOW", "attr": "默认", "checked": True, "custom": False, "patterns": [], "targetNodeId": 4},
                ],
                "allowedNextNodeIds": [2, 3, 4],
            },
            "2": {
                "id": 2,
                "name": "微信邀约",
                "tag": "意向推进",
                "flowId": 10,
                "flowName": "主流程",
                "flowType": 10,
                "nodeType": 101,
                "aiword": "太好了，我加您微信发《志愿指南》可以吗？",
                "isBreak": False,
                "breakMode": 3,
                "breakPercent": 50,
                "branches": [
                    {"id": 11, "title": "同意", "sysName": "SYS_ACCEPT", "attr": "肯定", "checked": True, "custom": False, "patterns": ["可以", "好"], "targetNodeId": 4},
                ],
                "allowedNextNodeIds": [4],
            },
            "3": {
                "id": 3,
                "name": "礼貌挂断",
                "tag": "拒绝结束",
                "flowId": 10,
                "flowName": "主流程",
                "flowType": 10,
                "nodeType": 301,
                "aiword": "好的不打扰您，再见！",
                "jumpType": "hangup",
                "jumpTargetFlowName": "结束失败",
                "isBreak": False,
                "branches": [],
                "allowedNextNodeIds": [],
            },
            "4": {
                "id": 4,
                "name": "成功挂断",
                "tag": "高意向成交",
                "flowId": 10,
                "flowName": "主流程",
                "flowType": 10,
                "nodeType": 301,
                "aiword": "马上加您微信发资料，再见！",
                "jumpType": "hangup",
                "jumpTargetFlowName": "结束成功",
                "setGrade": True,
                "grade": "A类(较强)",
                "isBreak": False,
                "branches": [],
                "allowedNextNodeIds": [],
            },
            "201": {
                "id": 201,
                "name": "选择校区",
                "tag": "多轮预约",
                "flowId": 20,
                "flowName": "多轮校区预约",
                "flowType": 20,
                "nodeType": 101,
                "aiword": "请问您去文三路还是滨江方便？",
                "isBreak": True,
                "breakMode": 1,
                "breakPercent": 0,
                "branches": [
                    {"id": 21, "title": "选定", "sysName": "SYS_ACCEPT", "attr": "肯定", "checked": True, "custom": False, "patterns": ["文三路", "滨江"], "targetNodeId": 202},
                ],
                "allowedNextNodeIds": [202],
            },
            "202": {
                "id": 202,
                "name": "多轮返回主流程",
                "tag": "多轮结束",
                "flowId": 20,
                "flowName": "多轮校区预约",
                "flowType": 20,
                "nodeType": 301,
                "aiword": "好的已帮您登记校区。",
                "jumpType": "next",
                "isBreak": False,
                "branches": [],
                "allowedNextNodeIds": [],
            },
        },
        "knowledge": [
            {
                "id": 501,
                "title": "学费咨询",
                "kbType": "业务问题",
                "tag": "价格咨询",
                "highPriority": True,
                "patterns": ["学费", "多少钱"],
                "answerType": "single",
                "jumpType": "wait",
                "followMain": True,
                "setGrade": True,
                "grade": "B类(一般)",
                "joinBlack": False,
                "voices": [{"text": "指南免费发给您，一对一服务按需透明报价。"}],
            },
            {
                "id": 502,
                "title": "校区地址多轮",
                "kbType": "业务问题",
                "tag": "到校咨询",
                "highPriority": False,
                "patterns": ["地址", "校区"],
                "answerType": "multi",
                "multiFlowId": 20,
                "jumpType": "wait",
                "followMain": True,
                "setGrade": False,
                "grade": "",
                "joinBlack": False,
                "voices": [{"text": "我们在文三路和滨江都有中心。"}],
            },
        ],
        "afterCallRules": [
            {"id": 1, "grade": "A类(较强)", "conditions": [{"field": "肯定次数", "op": ">=", "value": "2"}]},
        ],
        "settings": {"defaultGrade": "C类(很少)"},
        "semanticLabels": [{"id": 1, "name": "价格敏感", "patterns": ["学费", "多少钱"]}],
    }


def _graph_with_a_jump_chain(head_break: bool) -> dict:
    """The sample script with a refusal that runs through a jump node (301) straight into a question: the two
    sentences are spoken as one line. `head_break` is whether the jump node's sentence may be interrupted."""
    graph = _sample_compiled_graph()
    graph["flows"]["10"]["nodeIds"] = [1, 2, 3, 4, 5, 6]
    graph["nodes"]["5"] = {
        "id": 5,
        "name": "挽回跳转",
        "flowId": 10,
        "flowName": "主流程",
        "flowType": 10,
        "nodeType": 301,
        "aiword": "同学家长您先别急着拒绝，",
        "jumpType": "next",
        "resolvedJumpNodeId": 6,
        "isBreak": head_break,
        "breakMode": 2,
        "breakPercent": 20,
        "branches": [],
        "allowedNextNodeIds": [6],
    }
    graph["nodes"]["6"] = {
        "id": 6,
        "name": "再问一次",
        "flowId": 10,
        "flowName": "主流程",
        "flowType": 10,
        "nodeType": 101,
        "aiword": "就两分钟，我先把政策给您讲清楚可以吗？",
        "isBreak": True,
        "breakMode": 3,
        "breakPercent": 40,
        "branches": [],
        "allowedNextNodeIds": [],
    }
    graph["nodes"]["1"]["branches"][1]["targetNodeId"] = 5
    graph["nodes"]["1"]["allowedNextNodeIds"] = [2, 3, 4, 5]
    return graph


@pytest.mark.asyncio
async def test_guard1_stale_epoch_and_guard2_dedup():
    engine = DialogueEngine()
    graph = _sample_compiled_graph()
    s = engine.start_session(graph)
    assert s["turnEpoch"] == 1
    assert s["currentNodeId"] == 1

    # Valid turn advances epoch 1 -> 2 and node 1 -> 2
    r1 = await engine.step_session(s["sessionId"], "是的，今年高三", client_epoch=1, utterance_id="u-1")
    assert r1["turnEpoch"] == 2
    assert r1["currentNodeId"] == 2
    assert not r1["decisionTrace"]["dropped"]

    # Guard 1: Stale epoch packet (client_epoch=1 < 2) MUST be dropped without moving node 2
    r_stale = await engine.step_session(s["sessionId"], "不需要挂了", client_epoch=1)
    assert r_stale["decisionTrace"]["dropped"] is True
    assert r_stale["decisionTrace"]["dropReason"] == "STALE_EPOCH"
    assert r_stale["currentNodeId"] == 2
    assert r_stale["turnEpoch"] == 2

    # Guard 2: Duplicate utterance_id MUST be dropped
    r_dup = await engine.step_session(s["sessionId"], "可以", client_epoch=2, utterance_id="u-1")
    assert r_dup["decisionTrace"]["dropped"] is True
    assert r_dup["decisionTrace"]["dropReason"] == "DUPLICATE_UTTERANCE"
    assert r_dup["currentNodeId"] == 2


@pytest.mark.asyncio
async def test_guard3_self_echo_and_interrupt_gate():
    engine = DialogueEngine()
    graph = _sample_compiled_graph()
    s = engine.start_session(graph)

    # Self-echo during AI playback is dropped
    r_echo = await engine.step_session(
        s["sessionId"], "这边是新远通升学规划中心", ai_speaking=True, playback_progress_pct=80
    )
    assert r_echo["decisionTrace"]["dropped"] is True
    assert r_echo["decisionTrace"]["dropReason"] == "SELF_ECHO_DROPPED"
    assert r_echo["currentNodeId"] == 1

    # Early barge-in before breakPercent (10% < 30%) is dropped
    r_early = await engine.step_session(
        s["sessionId"], "是的", ai_speaking=True, playback_progress_pct=10
    )
    assert r_early["decisionTrace"]["dropped"] is True
    assert r_early["decisionTrace"]["dropReason"] == "INTERRUPT_BEFORE_THRESHOLD"

    # breakMode=3 non-keyword noise during playback is dropped
    r_noise = await engine.step_session(
        s["sessionId"], "喂喂听得到吗", ai_speaking=True, playback_progress_pct=60
    )
    assert r_noise["decisionTrace"]["dropped"] is True
    assert r_noise["decisionTrace"]["dropReason"] == "INTERRUPT_KEYWORD_ONLY"

    # Move to node 2 (isBreak=False): any barge-in during playback is forbidden
    r_adv = await engine.step_session(s["sessionId"], "高三", ai_speaking=False)
    assert r_adv["currentNodeId"] == 2
    r_forbid = await engine.step_session(s["sessionId"], "可以", ai_speaking=True, playback_progress_pct=80)
    assert r_forbid["decisionTrace"]["dropped"] is True
    assert r_forbid["decisionTrace"]["dropReason"] == "INTERRUPT_FORBIDDEN"


@pytest.mark.asyncio
async def test_guard5_kb_and_multiturn_preserve_main_cursor():
    engine = DialogueEngine()
    graph = _sample_compiled_graph()
    s = engine.start_session(graph)

    # Single-turn KB side-question locks main_resume_node_id at 1
    r_kb = await engine.step_session(s["sessionId"], "你们学费多少钱")
    assert r_kb["decisionTrace"]["matchedBy"] == "KB_HIGH"
    assert r_kb["currentNodeId"] == 1
    assert r_kb["mainResumeNodeId"] == 1
    assert "价格敏感" in r_kb["semanticHits"]

    # Multi-turn KB enters flow 20 (node 201) while keeping main_resume_node_id = 1
    r_m1 = await engine.step_session(s["sessionId"], "你们校区地址在哪")
    assert r_m1["currentNodeId"] == 201
    assert r_m1["mainResumeNodeId"] == 1

    # Completing multi-turn flow returns cleanly to locked main node 1!
    r_m2 = await engine.step_session(s["sessionId"], "文三路比较方便")
    assert r_m2["currentNodeId"] == 1
    assert "GUARD_5_MULTI_RETURN_MAIN" in r_m2["decisionTrace"]["guardsTriggered"]

    # Subsequent main-flow reply still advances cleanly 1 -> 2
    r_next = await engine.step_session(s["sessionId"], "是的，今年高三")
    assert r_next["currentNodeId"] == 2


@pytest.mark.asyncio
async def test_guard6_bounded_repeat_and_shield_and_batch_api():
    engine = DialogueEngine()
    graph = _sample_compiled_graph()
    shields = [{"enabled": True, "name": "投诉预警", "joinGlobalPool": True, "words": ["12315", "投诉你们"]}]

    # Bounded repeat once (repeatCount=1), second unrecognized goes to SYS_UNKNOW -> node 4
    s = engine.start_session(graph)
    r_rep = await engine.step_session(s["sessionId"], "嗯哼随机无关词一", shield_rules=shields)
    assert r_rep["decisionTrace"]["matchedBy"] == "REPEAT"
    assert r_rep["currentNodeId"] == 1

    r_unk = await engine.step_session(s["sessionId"], "嗯哼随机无关词二", shield_rules=shields)
    assert r_unk["decisionTrace"]["matchedBy"] == "SYS_UNKNOW"
    assert r_unk["currentNodeId"] == 4
    assert r_unk["callEnded"] is True

    # Shield intercept terminates immediately (including custom_words even when autoBlacklistEnabled=False)
    s2 = engine.start_session(graph)
    r_shield = await engine.step_session(s2["sessionId"], "再打我就去12315投诉你们", shield_rules=shields)
    assert r_shield["decisionTrace"]["matchedBy"] == "SHIELD"
    assert r_shield["callEnded"] is True
    assert r_shield["joinBlacklist"] is True

    custom_shield = [{"ruleType": "custom_words", "enabled": False, "autoBlacklistEnabled": False, "name": "专属拦截词库", "words": ["滚"]}]
    s3 = engine.start_session(graph)
    r_custom = await engine.step_session(s3["sessionId"], "滚", shield_rules=custom_shield)
    assert r_custom["decisionTrace"]["matchedBy"] == "SHIELD"
    assert r_custom["callEnded"] is True
    assert r_custom["joinBlacklist"] is False

    # Verify HTTP internal sim/batch endpoint with TestClient
    app = create_app(auto_bootstrap=False)
    app.state.runtime.shield_rules = shields
    client = TestClient(app)
    resp = client.post(
        "/internal/v1/sim/batch",
        headers={"X-Internal-Token": INTERNAL_TOKEN},
        json={"scriptId": 101, "compiledGraph": graph},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["passedCases"] == body["totalCases"] == 5
