"""Tests for LiveCallExecutor: ring->answer->turn->handover AI mute->shield intercept->hangup."""
from __future__ import annotations

import asyncio
import sys
from pathlib import Path
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from app.call_executor import LiveCallExecutor
from app.dialogue_engine import DialogueEngine
from app.state import RuntimeState
from test_anti_jump_engine import _sample_compiled_graph


@pytest.mark.asyncio
async def test_live_call_handover_mutes_ai_and_hangup_cleans_up():
    state = RuntimeState()
    state.shield_rules = [
        {"ruleType": "system_cat", "enabled": True, "name": "投诉预警", "joinGlobalPool": True, "words": ["滚", "12315"]}
    ]
    engine = DialogueEngine()
    events: list[dict] = []

    async def fake_notify(evt: dict) -> None:
        events.append(evt)

    executor = LiveCallExecutor(state, engine, fake_notify)
    graph = _sample_compiled_graph()
    bg: set[asyncio.Task] = set()

    def spawn(coro):
        t = asyncio.create_task(coro)
        bg.add(t)
        t.add_done_callback(bg.discard)
        return t

    res = executor.start_call(
        call_uuid="call-test-001",
        tenant_id="1",
        script_id="101",
        graph=graph,
        phone="13800138111",
        customer_name="张先生",
        auto_customer=False,
        spawn_fn=spawn,
    )
    assert res["accepted"] is True
    await asyncio.sleep(0.7)
    assert any(e["type"] == "call.answered" for e in events)
    assert any(e["type"] == "call.turn" and e["role"] == "ai" for e in events)

    # Normal customer turn triggers AI reply
    r1 = await executor.control_call("call-test-001", "customer_say", "你们学费多少钱")
    assert r1["ok"] is True
    assert r1["engineResult"]["decisionTrace"]["matchedBy"] == "KB_HIGH"

    # Human takeover mutes AI engine completely on subsequent customer speech
    await executor.control_call("call-test-001", "handover")
    r_muted = await executor.control_call("call-test-001", "customer_say", "滚")
    assert r_muted["mutedByHandover"] is True
    assert not any(e["type"] == "call.ended" for e in events)

    # Resume AI, then shield word immediately ends call and cleans up active_calls
    await executor.control_call("call-test-001", "resume_ai")
    with pytest.raises(ValueError):
        await executor.control_call("call-test-001", "agent_say", "未接管不可人工回复")
    r_shield = await executor.control_call("call-test-001", "customer_say", "滚")
    assert r_shield["engineResult"]["callEnded"] is True
    assert any(e["type"] == "call.ended" for e in events)
    assert "call-test-001" not in state.active_calls

    # Stale idle session is reaped automatically and frees active_calls
    executor.start_call(
        call_uuid="call-stale-002",
        tenant_id="1",
        script_id="101",
        graph=graph,
        phone="13800138222",
        customer_name="李女士",
        auto_customer=False,
        spawn_fn=spawn,
    )
    await asyncio.sleep(0.6)
    executor._calls["call-stale-002"].last_activity_at -= 1000.0
    reaped = await executor.reap_stale_sessions(max_idle_sec=900.0)
    assert reaped == 1
    assert "call-stale-002" not in state.active_calls
