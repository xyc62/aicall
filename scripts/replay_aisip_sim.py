#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用 aisip 真实通话（按宽带类流程筛选）的客户话术，逐轮回放 aicall 的话术仿真接口。

- 数据来源：aisip 库 calls + transcripts（只读），连接参数由环境变量提供
- 被测对象：aicall 租户 2（卡狐科技）话术「宽带-简易版」(script_id=3) 的 sim/start + sim/turn
- 输出：<LOG_DIR>/sim_report_YYYYMMDD_HHMM.json 与逐轮明细 jsonl

环境变量：
  AICALL_API             aicall 后端地址（默认 http://127.0.0.1:8080）
  AICALL_SESSION_SECRET  后端会话签名密钥（缺省取开发环境默认值）
  AICALL_SIM_USER_ID / AICALL_SIM_USERNAME / AICALL_SIM_ROLE / AICALL_SIM_TOKEN_VERSION
                         自签会话所用的执行者身份（默认 3 / kafox_admin / TENANT_ADMIN / 2）
  AICALL_TENANT_ID       被测租户（默认 2）
  AICALL_SCRIPT_ID       被测话术（默认 3）
  AICALL_LOG_DIR         报告输出目录（默认当前目录下 logs）
  AISIP_DB_HOST / AISIP_DB_PORT / AISIP_DB_USER / AISIP_DB_PASSWORD / AISIP_DB_NAME
                         aisip 库只读连接参数（密码不设默认值，必须由环境变量提供）
  AISIP_FLOW_LIKE        流程名 LIKE 条件，逗号分隔（默认 %宽带%）
"""
import base64
import hmac
import hashlib
import json
import os
import sys
import time
import datetime as dt

import httpx
import pymysql

AICALL_API = os.getenv("AICALL_API", "http://127.0.0.1:8080").rstrip("/")
TENANT_ID = os.getenv("AICALL_TENANT_ID", "2")
SCRIPT_ID = int(os.getenv("AICALL_SCRIPT_ID", "3"))
SECRET = os.getenv("AICALL_SESSION_SECRET", "aicall-dev-session-secret-change-in-prod-32bytes").encode()
SIM_USER_ID = os.getenv("AICALL_SIM_USER_ID", "3")
SIM_USERNAME = os.getenv("AICALL_SIM_USERNAME", "kafox_admin")
SIM_ROLE = os.getenv("AICALL_SIM_ROLE", "TENANT_ADMIN")
SIM_TOKEN_VERSION = os.getenv("AICALL_SIM_TOKEN_VERSION", "2")
LOG_DIR = os.getenv("AICALL_LOG_DIR", os.path.join(os.getcwd(), "logs"))
FLOW_LIKE = [
    x.strip()
    for x in os.getenv("AISIP_FLOW_LIKE", "%宽带%").split(",")
    if x.strip()
]

AISIP_DB = dict(
    host=os.getenv("AISIP_DB_HOST", "127.0.0.1"),
    port=int(os.getenv("AISIP_DB_PORT", "3306")),
    user=os.getenv("AISIP_DB_USER", ""),
    password=os.getenv("AISIP_DB_PASSWORD", ""),
    database=os.getenv("AISIP_DB_NAME", "aisip"),
    charset="utf8mb4",
    cursorclass=pymysql.cursors.DictCursor,
)


def b64u(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def mint_token() -> str:
    exp = int(time.time()) + 7200
    payload = b64u(f"{SIM_USER_ID}|{SIM_USERNAME}|{SIM_ROLE}|{SIM_TOKEN_VERSION}|{exp}".encode())
    sig = b64u(hmac.new(SECRET, payload.encode(), hashlib.sha256).digest())
    return payload + "." + sig


def load_calls(limit=None):
    if not AISIP_DB["password"]:
        raise SystemExit("缺少环境变量 AISIP_DB_PASSWORD（aisip 只读库密码）")
    conn = pymysql.connect(**AISIP_DB)
    cur = conn.cursor()
    where = " or ".join(["c.flow_name like %s"] * len(FLOW_LIKE))
    sql = (f"select c.call_id, c.flow_name, c.intent_level, c.outcome, c.duration, c.started_at, "
           f"c.direction, c.number, t.messages from calls c join transcripts t on t.call_id = c.call_id "
           f"where ({where}) and t.messages like %s order by c.started_at asc")
    cur.execute(sql, [*FLOW_LIKE, "%caller%"])
    rows = cur.fetchall()
    conn.close()
    out = []
    for r in rows:
        try:
            msgs = json.loads(r["messages"] or "[]")
        except Exception:
            continue
        callers = []
        for m in msgs:
            if not isinstance(m, dict) or m.get("role") != "caller":
                continue
            txt = str(m.get("text") or "").strip()
            if txt:
                callers.append(txt)
        if not callers:
            continue
        out.append(dict(call_id=r["call_id"], flow=r["flow_name"], intent_level=r["intent_level"],
                        outcome=r["outcome"], duration=r["duration"], started_at=r["started_at"],
                        callers=callers[:40]))
    if limit:
        out = out[:limit]
    return out


def run_replay(calls, log, report_path):
    client = httpx.Client(base_url=AICALL_API, cookies={"AICALL_SESSION": mint_token()}, timeout=60.0)
    rows = []
    t0 = time.time()
    for idx, c in enumerate(calls, 1):
        rec = dict(call_id=c["call_id"], flow=c["flow"], intent_level=c["intent_level"] or "",
                   outcome=c["outcome"] or "", aisip_duration=round(float(c["duration"] or 0), 1),
                   aisip_caller_turns=len(c["callers"]), started_at=c["started_at"])
        turns = []
        try:
            r = client.post(f"/api/v1/bot/scripts/{SCRIPT_ID}/sim/start",
                            json={"mode": "text", "variables": {"name": "周先生", "city": "杭州"}})
            j = r.json()
            d = j.get("data") or {}
            if r.status_code != 200 or not d.get("sessionId"):
                rec["error"] = f"sim/start {r.status_code}: {j.get('message')}"
                rows.append(rec)
                log.write(json.dumps(dict(call_id=c["call_id"], error=rec["error"], step="start"), ensure_ascii=False) + "\n")
                log.flush()
                continue
            sid = d["sessionId"]
            rec["greeting_node"] = (d.get("currentNodeId"))
            epoch = d.get("turnEpoch", 1)
            rec["start_grade"] = d.get("grade", "")
            for seq, text in enumerate(c["callers"], 1):
                r = client.post(f"/api/v1/bot/scripts/{SCRIPT_ID}/sim/turn",
                                json={"sessionId": sid, "text": text, "clientEpoch": epoch})
                j = r.json()
                d = j.get("data") or {}
                if r.status_code != 200 or not d:
                    turns.append(dict(seq=seq, text=text, error=f"{r.status_code}: {j.get('message')}"))
                    break
                tr = d.get("decisionTrace") or {}
                bot_msgs = d.get("messages") or []
                turns.append(dict(
                    seq=seq, text=text,
                    matchedBy=tr.get("matchedBy", ""), matchedRule=tr.get("matchedRule", ""),
                    dropped=bool(tr.get("dropped")), dropReason=tr.get("dropReason", ""),
                    fromNode=tr.get("fromNodeName", ""), toNode=tr.get("toNodeName", ""),
                    guards=tr.get("guardsTriggered") or [],
                    callEnded=bool(d.get("callEnded")), endReason=d.get("endReason", ""),
                    grade=d.get("grade", ""), semanticHits=d.get("semanticHits") or [],
                    botText=" / ".join(str(m.get("text") or "")[:80] for m in bot_msgs),
                ))
                epoch = d.get("turnEpoch", epoch)
                if d.get("callEnded"):
                    break
        except Exception as exc:  # noqa: BLE001
            rec["error"] = f"{type(exc).__name__}: {exc}"
        rec["turns"] = turns
        rec["replayed"] = len(turns)
        valid = [t for t in turns if "error" not in t]
        rec["final_grade"] = valid[-1]["grade"] if valid else ""
        rec["ended"] = bool(valid and valid[-1]["callEnded"])
        rec["endReason"] = valid[-1]["endReason"] if valid else ""
        rec["dropped_cnt"] = sum(1 for t in valid if t["dropped"])
        rec["error_cnt"] = sum(1 for t in turns if "error" in t)
        rec["guards"] = sorted({g for t in valid for g in t["guards"]})
        rec["semantic_hits"] = sorted({h for t in valid for h in t["semanticHits"]})
        rows.append(rec)
        log.write(json.dumps(dict(call_id=c["call_id"], turns=turns, final_grade=rec["final_grade"],
                                  ended=rec["ended"], error=rec.get("error")), ensure_ascii=False) + "\n")
        log.flush()
        if idx % 20 == 0 or idx == len(calls):
            elapsed = time.time() - t0
            print(f"[{idx}/{len(calls)}] elapsed={elapsed:.0f}s last_grade={rec.get('final_grade')}", file=sys.stderr, flush=True)

    elapsed = time.time() - t0
    report = dict(generated_at=dt.datetime.now().isoformat(timespec="seconds"),
                  tenant_id=TENANT_ID, script_id=SCRIPT_ID, elapsed_sec=round(elapsed, 1),
                  calls=rows)
    with open(report_path, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False)
    return report


def main():
    limit = int(sys.argv[1]) if len(sys.argv) > 1 else None
    os.makedirs(LOG_DIR, exist_ok=True)
    calls = load_calls(limit)
    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
    report_path = os.path.join(LOG_DIR, f"sim_report_{stamp}.json")
    detail_path = os.path.join(LOG_DIR, f"sim_detail_{stamp}.jsonl")
    with open(detail_path, "w", encoding="utf-8") as log:
        report = run_replay(calls, log, report_path)
    print("REPORT", report_path)
    print("DETAIL", detail_path)


if __name__ == "__main__":
    main()
