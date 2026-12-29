"""System keyword library: a branch that inherits also answers to its category's shared words, refusals outrank the
denials and affirmations they contain, and a branch that opted out only hears its own node words."""
from __future__ import annotations

import copy
import sys
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))

from app.dialogue_engine import DialogueEngine, _find_upheld, _match_answer_patterns
from app.main import INTERNAL_TOKEN, create_app
from test_anti_jump_engine import _sample_compiled_graph

AFFIRM, DENY, REFUSE, UNKNOWN = 2, 5, 3, 4  # where each branch of the entry node leads
LIBRARY = {
    "dialogue": {
        "enabled": True,
        "accept": ["是的", "可以", "方便", "有兴趣"],
        "deny": ["不是", "没有", "不可以", "不方便"],
        "refuse": ["不需要", "不用了", "不感兴趣", "没兴趣", "没必要", "没时间"],
    }
}


def _graph(overrides: dict[str, dict] | None = None) -> dict:
    """The sample script carrying the branches a new node starts from, in the order that exposed the routing bug:
    the affirmation has the lowest id and holds only generic words."""
    graph = _sample_compiled_graph()
    graph["nodes"]["5"] = {
        "id": 5,
        "name": "否定处理",
        "flowId": 10,
        "flowName": "主流程",
        "flowType": 10,
        "nodeType": 301,
        "aiword": "好的，那您考虑清楚了再联系我。",
        "jumpType": "hangup",
        "jumpTargetFlowName": "结束失败",
        "isBreak": False,
        "branches": [],
        "allowedNextNodeIds": [],
    }
    graph["flows"]["10"]["nodeIds"].append(5)
    graph["nodes"]["1"]["branches"] = [
        {"id": 1, "title": "肯定", "sysName": "SYS_ACCEPT", "attr": "肯定", "checked": True, "custom": False, "patterns": ["方便", "可以"], "targetNodeId": AFFIRM},
        {"id": 2, "title": "否定", "sysName": "SYS_DENY", "attr": "否定", "checked": True, "custom": False, "patterns": [], "targetNodeId": DENY},
        {"id": 3, "title": "拒绝", "sysName": "SYS_REFUSE", "attr": "拒绝", "checked": True, "custom": False, "patterns": ["不需要"], "targetNodeId": REFUSE},
        {"id": 4, "title": "未识别", "sysName": "SYS_UNKNOW", "attr": "默认", "checked": True, "custom": False, "patterns": [], "targetNodeId": UNKNOWN},
    ]
    graph["nodes"]["1"]["allowedNextNodeIds"] = [AFFIRM, DENY, REFUSE, UNKNOWN]
    for title, fields in (overrides or {}).items():
        next(b for b in graph["nodes"]["1"]["branches"] if b["title"] == title).update(fields)
    return graph


async def _route(text: str, configs: dict | None = None, graph: dict | None = None, **step) -> dict:
    engine = DialogueEngine()
    session_id = engine.start_session(graph or _graph())["sessionId"]
    res = await engine.step_session(session_id, text, engine_configs=configs or {}, **step)
    return res["decisionTrace"]


@pytest.mark.parametrize(
    "text, target", [("不方便", DENY), ("不可以", DENY), ("不感兴趣", REFUSE), ("不是", DENY), ("不需要", REFUSE)]
)
async def test_a_negative_answer_is_never_swallowed_by_the_affirmative_word_it_contains(text: str, target: int):
    assert (await _route(text, LIBRARY))["toNodeId"] == target


@pytest.mark.parametrize("saved_as", [{}, {"useSysKeys": True}], ids=["field absent", "field true"])
async def test_a_branch_inherits_unless_it_says_otherwise(saved_as: dict):
    # A graph saved before the field existed carries no useSysKeys at all and must keep inheriting
    assert (await _route("不是", LIBRARY, _graph({"否定": saved_as})))["toNodeId"] == DENY


async def test_a_branch_that_opted_out_only_hears_its_own_words():
    graph = _graph({"否定": {"useSysKeys": False}, "拒绝": {"useSysKeys": False, "patterns": []}})
    assert (await _route("不是", LIBRARY, graph))["matchedBy"] == "REPEAT"
    assert (await _route("不感兴趣", LIBRARY, graph))["matchedBy"] == "REPEAT"


async def test_a_disabled_library_leaves_only_the_node_words():
    configs = copy.deepcopy(LIBRARY)
    configs["dialogue"]["enabled"] = False
    assert (await _route("不是", configs))["matchedBy"] == "REPEAT"
    assert (await _route("不感兴趣", configs))["matchedBy"] == "REPEAT"
    assert (await _route("方便", configs))["toNodeId"] == AFFIRM
    assert (await _route("不需要", configs))["toNodeId"] == REFUSE


async def test_an_unchecked_branch_is_not_brought_back_by_shared_words():
    assert (await _route("不是", LIBRARY, _graph({"否定": {"checked": False}})))["matchedBy"] == "REPEAT"


async def test_refusal_outranks_affirmation_on_node_words_alone():
    # No library in this one: the branch order alone decides, whichever branch has the smaller id
    graph = _graph({"肯定": {"patterns": ["需要"]}, "拒绝": {"patterns": ["不需要"]}})
    assert (await _route("不需要", None, graph))["toNodeId"] == REFUSE
    assert (await _route("太需要了", None, graph))["toNodeId"] == AFFIRM


async def test_a_custom_branch_still_outranks_every_system_branch():
    graph = _graph()
    graph["nodes"]["1"]["branches"].append({
        "id": 9, "title": "不要发票", "sysName": None, "attr": "自定义", "checked": True, "custom": True,
        "patterns": ["不需要发票"], "targetNodeId": UNKNOWN,
    })
    trace = await _route("不需要发票", LIBRARY, graph)
    assert trace["toNodeId"] == UNKNOWN and trace["matchedBy"] == "BRANCH_CUSTOM"


async def test_shared_words_are_literal_not_regular_expressions():
    configs = {"dialogue": {"enabled": True, "deny": ["可以吗?"], "refuse": []}}
    # As a pattern "可以吗?" would also catch "可以"; as a word it does not
    assert (await _route("可以吧", configs))["toNodeId"] == AFFIRM
    assert (await _route("可以吗?", configs))["toNodeId"] == DENY


@pytest.mark.parametrize(
    "text",
    [
        "有没有优惠", "是不是你们公司", "可不可以先发资料", "行不行你看着办", "需不需要身份证", "有没兴趣",
        "方便不方便？", "需要不需要", "有没有兴趣了解一下", "有没必要", "有没有时间", "有没有兴趣",
    ],
)
async def test_an_a_not_a_question_is_not_the_negative_answer_it_contains(text: str):
    # Every one of these holds a denial or a refusal, and most also hold the affirmation they echo; none is an answer
    graph = _graph({"肯定": {"patterns": []}})
    assert (await _route(text, LIBRARY, graph))["matchedBy"] == "REPEAT"


@pytest.mark.parametrize("text, target", [("有没有？没有", DENY), ("我不是,也不需要", REFUSE), ("现在不方便", DENY)])
async def test_a_real_negative_is_still_heard_next_to_a_question(text: str, target: int):
    # The exclusion is exact: only the character right before the word can turn it into a question
    assert (await _route(text, LIBRARY))["toNodeId"] == target


@pytest.mark.parametrize("text", ["特别有兴趣", "特别方便", "区别就是可以", "别人也说可以", "性别没关系可以"])
async def test_a_word_behind_an_unrelated_bie_is_not_negated(text: str):
    # "别" also sits inside 特别 / 区别 / 别人 / 性别, and "特别有兴趣" is as affirmative as they come
    assert (await _route(text, LIBRARY))["toNodeId"] == AFFIRM


@pytest.mark.parametrize("text", ["您别挂了，我再讲两句", "别挂了听我说", "还是别挂了", "我们都别挂了"])
async def test_a_keyword_behind_an_ordering_bie_is_negated(text: str):
    # Scripts written before the shared lists existed keep "挂了" among their own refusal words; a customer who
    # asks us to stay on the line must not be sent to the hang-up branch by it
    graph = _graph({"拒绝": {"patterns": ["挂了", "别打"]}})
    assert (await _route(text, None, graph))["matchedBy"] == "REPEAT"
    assert (await _route("那我先挂了", None, graph))["toNodeId"] == REFUSE
    assert (await _route("你们别打过来了", None, graph))["toNodeId"] == REFUSE


@pytest.mark.parametrize("text", ["不方便", "不可以", "是不是", "需不需要"])
async def test_node_words_on_a_yes_no_branch_obey_the_same_rule(text: str):
    # With the library off only node words remain, and "可以" inside "不可以" still is not an affirmation
    graph = _graph({
        "肯定": {"patterns": ["可以", "方便", "是", "需要"]},
        "否定": {"useSysKeys": False},
        "拒绝": {"useSysKeys": False, "patterns": []},
    })
    assert (await _route(text, None, graph))["matchedBy"] == "REPEAT"
    assert (await _route("可以的", None, graph))["toNodeId"] == AFFIRM
    # "是" is a single character and therefore a whole clause: "是" answers, "是需要" is left to the other words
    assert (await _route("是", None, graph))["toNodeId"] == AFFIRM


SINGLE_POSITIVE = ["好", "好。", "嗯，好", "嗯好", "哦好", "那好吧", "好呀", "对。", "嗯对", "对，是我", "行", "行吧", "行，你说"]
SINGLE_NEGATIVE = [
    "你好", "你好。", "您好", "对不起", "银行", "重要", "主要", "好好想想", "好久不见", "好吗", "行吗", "对吗",
    "好？", "对？", "不好", "不对", "不行", "不要",
]
# The same clause shapes for each single word the lists may hold
SINGLE_CASES = [
    *[(char, text) for char in "好对行要" for text in (char, f"{char}。", f"嗯，{char}", f"嗯{char}", f"哦{char}", f"那{char}吧", f"{char}呀")],
    ("好", "好。"), ("好", "嗯，好"), ("好", "嗯好"), ("好", "哦好"), ("好", "那好吧"), ("好", "好呀"),
    ("对", "对。"), ("对", "嗯对"), ("对", "对，是我"),
    ("行", "行"), ("行", "行吧"), ("行", "行，你说"), ("行", "那行啊"),
    ("要", "要"), ("要", "要吧"),
]
SINGLE_REJECTS = [(char, text) for char in "好对行要" for text in SINGLE_NEGATIVE + [f"{char}吗", f"不{char}", f"那{char}的"]]


def _single_char_graph(char: str) -> dict:
    """Only the affirmation's node word can move the call; nothing is inherited."""
    return _graph({"肯定": {"patterns": [char]}, "否定": {"useSysKeys": False}, "拒绝": {"useSysKeys": False, "patterns": []}})


def _single_char_library(char: str) -> dict:
    """The affirmation as a shared word alone, with the node's own affirmation words removed."""
    return {"dialogue": {"enabled": True, "accept": [char], "deny": [], "refuse": []}}


@pytest.mark.parametrize("char, text", SINGLE_CASES)
async def test_a_single_node_word_answers_to_a_whole_clause(char: str, text: str):
    assert (await _route(text, None, _single_char_graph(char)))["toNodeId"] == AFFIRM


@pytest.mark.parametrize("char, text", SINGLE_REJECTS)
async def test_a_single_node_word_is_not_heard_inside_a_longer_word_or_a_question(char: str, text: str):
    assert (await _route(text, None, _single_char_graph(char)))["matchedBy"] == "REPEAT"


@pytest.mark.parametrize("char, text", SINGLE_CASES)
async def test_a_single_shared_word_answers_to_a_whole_clause(char: str, text: str):
    assert (await _route(text, _single_char_library(char), _graph({"肯定": {"patterns": []}})))["toNodeId"] == AFFIRM


@pytest.mark.parametrize("char, text", SINGLE_REJECTS)
async def test_a_single_shared_word_is_not_heard_inside_a_longer_word_or_a_question(char: str, text: str):
    assert (await _route(text, _single_char_library(char), _graph({"肯定": {"patterns": []}})))["matchedBy"] == "REPEAT"


@pytest.mark.parametrize("char", list("好对行要嗯"))
def test_the_single_character_rule_holds_for_every_such_word(char: str):
    # "嗯" alone is pure filler, which the engine drops before any branch is asked, so it is checked where the
    # word is read
    assert _find_upheld(char, char)
    assert _find_upheld(char, f"嗯，{char}，你继续")
    assert _match_answer_patterns([char], f"{char}吧") == char
    for text in (f"你{char}", f"{char}吗", f"{char}？", f"不{char}", f"那{char}的"):
        assert not _find_upheld(char, text), text
        assert _match_answer_patterns([char], text) is None, text
    # A lone character that is a regular-expression metacharacter is still a pattern
    assert _match_answer_patterns(["."], "可以") == "."


async def test_a_custom_branch_is_a_topic_and_matches_whatever_the_sentence_says():
    graph = _graph({"肯定": {"patterns": []}, "否定": {"useSysKeys": False}})
    graph["nodes"]["1"]["branches"].append({
        "id": 9, "title": "加微信", "sysName": None, "attr": "自定义", "checked": True, "custom": True,
        "patterns": ["加微信"], "targetNodeId": UNKNOWN,
    })
    assert (await _route("不加微信", None, graph))["matchedBy"] == "BRANCH_CUSTOM"


async def test_the_keyword_only_interrupt_gate_hears_the_shared_words_too():
    # "不是" is no node word and no knowledge item: without the library it could not cut the line at all
    on_air = {"ai_speaking": True, "playback_progress_pct": 60}
    trace = await _route("不是", LIBRARY, **on_air)
    assert trace["dropped"] is False and trace["toNodeId"] == DENY
    trace = await _route("不是", LIBRARY, _graph({"否定": {"useSysKeys": False}}), **on_air)
    assert trace["dropped"] is True and trace["dropReason"] == "INTERRUPT_KEYWORD_ONLY"


def _client() -> TestClient:
    app = create_app(auto_bootstrap=False)
    app.state.runtime.configs = copy.deepcopy(LIBRARY)
    return TestClient(app)


def test_the_manual_simulator_reads_the_shared_words():
    client = _client()
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    start = client.post("/internal/v1/sim/start", headers=headers, json={"compiledGraph": _graph()}).json()
    turn = client.post(
        "/internal/v1/sim/turn", headers=headers, json={"sessionId": start["sessionId"], "text": "不方便"}
    ).json()
    assert turn["decisionTrace"]["toNodeId"] == DENY


def test_the_batch_regression_reads_the_shared_words():
    client = _client()
    # The entry affirmation holds no node word: only the shared words can move the call on
    body = client.post(
        "/internal/v1/sim/batch",
        headers={"X-Internal-Token": INTERNAL_TOKEN},
        json={"scriptId": 101, "compiledGraph": _graph({"肯定": {"patterns": []}})},
    ).json()
    assert body["passedCases"] == body["totalCases"] == 5
    assert "节点 微信邀约" in body["cases"][0]["detail"]
