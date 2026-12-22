"""Dialogue noise filters aligned with aisip: filler words never become a turn, a voicemail greeting ends the call
as unanswered, and the unknown fallback rotates and gives up after three misses."""
from __future__ import annotations

import copy
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

from app import dialogue_engine as engine_module
from app.dialogue_engine import DialogueEngine
from test_anti_jump_engine import _graph_with_a_jump_chain, _sample_compiled_graph

FILLERS = ["喂喂", "啊哦", "呃", "唉", "哎 欸", "。"]
MISSES = ["今天天气不错啊", "qwertyuiop", "asdfghjkl", "zxcvbnmqwe"]  # words no branch and no knowledge item understands


async def _step(engine: DialogueEngine, session_id: str, text: str) -> dict:
    return await engine.step_session(session_id, text, tenant_id="1", script_id="101")


def _session() -> tuple[DialogueEngine, str]:
    engine = DialogueEngine()
    session_id = engine.start_session(_sample_compiled_graph(), {}, tenant_id="1", pinned=True)["sessionId"]
    return engine, session_id


async def test_filler_words_are_left_unanswered():
    engine = DialogueEngine()
    session_id = engine.start_session(_sample_compiled_graph(), {}, tenant_id="1", pinned=True)["sessionId"]
    for filler in FILLERS:
        res = await _step(engine, session_id, filler)
        trace = res["decisionTrace"]
        assert trace["dropped"] is True and trace["dropReason"] == "FILLER_ONLY" and "FILLER_GATE" in trace["guardsTriggered"]
        assert res["messages"] == [] and res["currentNodeId"] == 1
    # aisip keeps "嗯" out of the gate on purpose: on its own it is an agreeing answer and belongs to the routing layer
    res = await _step(engine, session_id, "嗯")
    assert res["decisionTrace"].get("dropped") is not True and "FILLER_GATE" not in res["decisionTrace"]["guardsTriggered"]


async def test_filler_characters_inside_real_words_do_not_gate():
    engine = DialogueEngine()
    session_id = engine.start_session(_sample_compiled_graph(), {}, tenant_id="1", pinned=True)["sessionId"]
    res = await _step(engine, session_id, "喂，是的")  # three characters: a real answer that happens to start with 喂
    assert res["decisionTrace"].get("dropped") is not True
    assert res["decisionTrace"]["toNodeId"] == 2


@pytest.mark.parametrize(
    "text",
    [
        "您好，您拨打的电话暂时无法接通",
        "您拨打的用户正忙，请在提示音后留言",
        "sorry，the subscriber is... 请不要挂断电话",
        "您拨打的用户暂时无法接听，将通过来电提醒通知对方",
    ],
)
async def test_a_voicemail_greeting_ends_the_call_as_unanswered(text: str):
    engine = DialogueEngine()
    session_id = engine.start_session(_sample_compiled_graph(), {}, tenant_id="1", pinned=True)["sessionId"]
    res = await _step(engine, session_id, text)
    assert res["callEnded"] is True and "留言台" in res["endReason"]
    assert res["decisionTrace"]["matchedBy"] == "VOICEMAIL_DETECTED" and res["messages"] == []
    assert "VOICEMAIL_DETECTED" in res["decisionTrace"]["guardsTriggered"]
    # The dialogue never moved: nobody was ever on the line
    assert res["currentNodeId"] == 1


@pytest.mark.parametrize("text", ["我这边信号不太好，你再说一遍", "暂时不方便接电话，晚点打给我", "我无法接受这个价格"])
async def test_ordinary_speech_is_not_mistaken_for_a_voicemail(text: str):
    engine = DialogueEngine()
    session_id = engine.start_session(_sample_compiled_graph(), {}, tenant_id="1", pinned=True)["sessionId"]
    res = await _step(engine, session_id, text)
    assert res["callEnded"] is False


async def test_the_unknown_fallback_rotates_and_gives_up_after_three_misses():
    engine, session_id = _session()
    await _step(engine, session_id, "是的，高三")  # -> node 2, which has no branch for words it does not understand
    wordings = []
    for miss in range(3):
        res = await _step(engine, session_id, MISSES[miss])
        assert res["callEnded"] is False and res["currentNodeId"] == 2  # the customer stays on the same question
        msg = res["messages"][0]
        wordings.append(msg["text"])
        assert msg["presetKey"] == f"fb_unknown_{miss % 2}" and msg["fallbackKey"] == "flow_2"
    assert wordings == list(engine_module.UNKNOWN_FALLBACKS) + [engine_module.UNKNOWN_FALLBACKS[0]]

    res = await _step(engine, session_id, MISSES[3])
    assert res["callEnded"] is True and res["endReason"] == "多次未识别，收尾挂机"
    msg = res["messages"][0]
    assert msg["text"] == engine_module.UNKNOWN_FALLBACK_EXCEED
    assert msg["presetKey"] == "fb_unknown_exceed" and msg["fallbackKey"] == "flow_2"


async def test_an_understood_answer_starts_the_fallback_count_over():
    # The opening question handles misses itself (a repeat, then its unknown branch), so park the customer on node 2
    # and let an answer there lead back to the same question
    graph = copy.deepcopy(_sample_compiled_graph())
    graph["nodes"]["2"]["branches"][0]["targetNodeId"] = 2
    graph["nodes"]["2"]["allowedNextNodeIds"] = [2, 4]
    engine = DialogueEngine()
    session_id = engine.start_session(graph, {}, tenant_id="1", pinned=True)["sessionId"]
    assert engine_module.UNKNOWN_FALLBACK_MAX == 3
    await _step(engine, session_id, "是的，高三")  # -> node 2
    for miss in range(2):
        await _step(engine, session_id, MISSES[miss])  # two misses on this question
    await _step(engine, session_id, "可以")  # then the customer answers it: the streak of misses is broken
    for miss in range(3):
        res = await _step(engine, session_id, MISSES[miss])  # three fresh misses on the new question
        assert res["callEnded"] is False and res["messages"][0]["text"] == engine_module.UNKNOWN_FALLBACKS[miss % 2]
    res = await _step(engine, session_id, MISSES[3])
    assert res["callEnded"] is True  # only now are the misses used up


def test_the_filters_match_the_aisip_reference():
    assert engine_module.FILLER_GATE_CHARS == frozenset("啊哦呃唔诶唉喂哎欸") and "嗯" not in engine_module.FILLER_GATE_CHARS
    assert engine_module.FILLER_GATE_MAX_CHARS == 2
    assert engine_module.UNKNOWN_FALLBACKS == ("在的，您请讲", "不好意思，我没听清，您再说一遍")
    assert engine_module.UNKNOWN_FALLBACK_MAX == 3
    assert engine_module.UNKNOWN_FALLBACK_EXCEED == "我们安排专员稍后与您联系，祝您生活愉快，再见。"


async def test_turns_dropped_by_a_guard_do_not_restart_the_fallback_count():
    engine, session_id = _session()
    await _step(engine, session_id, "是的，高三")  # -> node 2, which may not be interrupted while it plays
    for miss in range(3):
        res = await _step(engine, session_id, MISSES[miss])
        assert res["callEnded"] is False
        # The customer tries again while the question is still playing: the interrupt policy drops it, and a dropped
        # turn is not an understood one, so the run of misses carries on
        dropped = await engine.step_session(session_id, MISSES[3], tenant_id="1", script_id="101", ai_speaking=True)
        assert dropped["decisionTrace"]["dropReason"] == "INTERRUPT_FORBIDDEN"
    res = await _step(engine, session_id, MISSES[3])
    assert res["callEnded"] is True


async def test_our_own_echo_never_trips_the_voicemail_detector():
    engine, session_id = _session()
    line = "请不要挂断电话，马上为您转接专属顾问"
    engine._sessions[session_id].last_bot_texts = [line]  # a transfer line the AI has just said
    res = await engine.step_session(session_id, line, tenant_id="1", script_id="101", ai_speaking=True)
    assert res["callEnded"] is False and res["decisionTrace"]["dropReason"] == "SELF_ECHO_DROPPED"
    assert "GUARD_3_SELF_ECHO" in res["decisionTrace"]["guardsTriggered"]


async def test_the_voicemail_detector_can_be_switched_off():
    engine, session_id = _session()
    res = await engine.step_session(
        session_id, "您好，您拨打的电话暂时无法接通", tenant_id="1", script_id="101",
        engine_configs={"guards": {"voicemailDetectEnabled": False}},
    )
    assert res["callEnded"] is False and res["decisionTrace"]["matchedBy"] != "VOICEMAIL_DETECTED"


# ==================== intercept words ahead of the interrupt policy ====================

COMPLAINT = {
    "ruleType": "system_cat", "name": "投诉 / 敏感预警词", "enabled": True, "autoBlacklistEnabled": True,
    "words": ["滚", "骗子", "投诉你们", "黑名单"],
}
CARRIER = {
    "ruleType": "system_cat", "name": "空号 / 停机 / 关机提示", "enabled": True, "autoBlacklistEnabled": False,
    "words": ["暂时无法接通", "您拨打的电话已关机"],
}
APOLOGY = "非常抱歉打扰到您，这边立刻为您登记不再致电，祝您生活愉快，再见！"


async def _shielded(engine: DialogueEngine, session_id: str, text: str, **kw) -> dict:
    return await engine.step_session(
        session_id, text, tenant_id="1", script_id="101", shield_rules=[COMPLAINT, CARRIER], **kw
    )


async def test_an_intercept_word_is_honoured_before_the_interrupt_threshold():
    engine, session_id = _session()
    # 10% into the opening line, which may only be interrupted from 30%: an ordinary reply still waits...
    res = await _shielded(engine, session_id, "是的", ai_speaking=True, playback_progress_pct=10)
    assert res["decisionTrace"]["dropReason"] == "INTERRUPT_BEFORE_THRESHOLD"
    # ...but a complaint is acted on at once: apology, call ended, customer marked for the blacklist
    res = await _shielded(engine, session_id, "我要投诉你们", ai_speaking=True, playback_progress_pct=10)
    trace = res["decisionTrace"]
    assert res["callEnded"] is True and res["endReason"] == "天盾拦截：投诉 / 敏感预警词"
    assert res["joinBlacklist"] is True and trace["matchedBy"] == "SHIELD" and trace["matchedRule"].endswith("(投诉你们)")
    assert trace["guardsTriggered"] == ["GUARD_6_SHIELD_INTERCEPT"]  # no interrupt guard stands in front of it
    assert [m["text"] for m in res["messages"]] == [APOLOGY]


async def test_an_intercept_word_is_honoured_on_a_node_that_may_not_be_interrupted():
    engine, session_id = _session()
    await _step(engine, session_id, "是的，高三")  # -> node 2, which may not be interrupted at all
    res = await _shielded(engine, session_id, "可以", ai_speaking=True, playback_progress_pct=60)
    assert res["decisionTrace"]["dropReason"] == "INTERRUPT_FORBIDDEN"  # an ordinary answer still waits
    res = await _shielded(engine, session_id, "你们就是骗子", ai_speaking=True, playback_progress_pct=60)
    assert res["callEnded"] is True and "投诉" in res["endReason"] and res["joinBlacklist"] is True


async def test_a_single_character_intercept_word_is_not_lost_to_the_filler_gate():
    engine, session_id = _session()
    res = await _shielded(engine, session_id, "滚")
    assert res["callEnded"] is True and res["decisionTrace"]["matchedRule"].endswith("(滚)")


async def test_a_carrier_notice_intercept_word_ends_the_call_without_a_blacklist_entry():
    engine, session_id = _session()
    res = await _shielded(engine, session_id, "您拨打的电话已关机")
    assert res["callEnded"] is True and res["joinBlacklist"] is False and "空号" in res["endReason"]


async def test_our_own_echo_with_an_intercept_word_does_not_end_the_call():
    engine, session_id = _session()
    line = "我们是正规机构，绝不是骗子"
    engine._sessions[session_id].last_bot_texts = [line]  # our reassurance, coming back as echo
    res = await _shielded(engine, session_id, line, ai_speaking=True, playback_progress_pct=60)
    assert res["callEnded"] is False and res["decisionTrace"]["dropReason"] == "SELF_ECHO_DROPPED"


async def test_the_voicemail_detector_still_comes_before_the_intercept_words():
    engine, session_id = _session()
    res = await _shielded(engine, session_id, "您好，您拨打的电话暂时无法接通")
    assert res["decisionTrace"]["matchedBy"] == "VOICEMAIL_DETECTED" and res["joinBlacklist"] is False


# ==================== the policy of a line made of several sentences ====================

CHAIN_HEAD = "同学家长您先别急着拒绝，"
CHAIN_QUESTION = "就两分钟，我先把政策给您讲清楚可以吗？"


async def test_a_jump_chain_takes_the_strictest_interrupt_setting_of_its_sentences():
    for head_break, expected in ((False, "INTERRUPT_FORBIDDEN"), (True, "INTERRUPT_KB_ONLY")):
        engine = DialogueEngine()
        session_id = engine.start_session(
            _graph_with_a_jump_chain(head_break), {}, tenant_id="1", pinned=True
        )["sessionId"]
        assert engine.line_policy(engine._sessions[session_id]) == (True, 30, 3)  # the opening follows its own node

        res = await _step(engine, session_id, "不需要")  # the refusal runs through the jump node into the question
        assert [m["text"] for m in res["messages"]] == [CHAIN_HEAD, CHAIN_QUESTION]
        assert all("_nodeId" not in m for m in res["messages"])  # the bookkeeping stays inside the engine
        # Both may be interrupted only from 40% at the earliest, and the jump node lets only knowledge-base words in
        assert engine.line_policy(engine._sessions[session_id]) == (head_break, 40, 2)

        # 80% into that line, with the question (which on its own may be cut by any keyword) the current node
        res = await engine.step_session(
            session_id, "今天天气不错啊", tenant_id="1", script_id="101", ai_speaking=True, playback_progress_pct=80
        )
        assert res["decisionTrace"]["dropReason"] == expected
        assert engine._sessions[session_id].current_node_id == 6
        assert engine.line_policy(engine._sessions[session_id]) == (head_break, 40, 2)  # a dropped turn changes nothing


async def test_a_knowledge_base_answer_follows_the_node_it_was_asked_on():
    engine, session_id = _session()
    await _step(engine, session_id, "是的，高三")  # -> node 2, which may not be interrupted
    res = await _step(engine, session_id, "学费多少钱")  # a knowledge-base answer, which stays on node 2
    assert res["decisionTrace"]["matchedBy"] != "UNKNOWN" and engine._sessions[session_id].current_node_id == 2
    assert engine.line_policy(engine._sessions[session_id]) == (False, 50, 3)
