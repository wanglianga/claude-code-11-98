#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
派工与开炉执行服务 —— 端到端验证脚本（仅用 Python 标准库）。

覆盖题目指定的核对项：
  1. 两位调度争抢同一炉时段，恰好一成一拒（FURNACE_SLOT_CONFLICT + 异常待办）
  2. 一个批次被并发装进两炉，恰好一成一拒（LOT_DOUBLE_BOOKED + 部分唯一索引兜底）
  3. 开工回执重传幂等（duplicate=true，不产生第二次效果），异号回执 409
  4. 维护在试排后生效：确认时拒绝 MAINTENANCE_CONFLICT；确认后新增维护，开工旧指令被拒绝并 INVALIDATED
  5. 跨日等候窗口（23:50 就绪 / 次日 00:20 截止；合炉等到 23:58，次日 00:18 完工）
  6. 质量炉内暂停 -> 不可再派工 -> 无处置完工被拒 -> REWORK 处置 -> 完工产生同名工序的新履历
  7. 缺完工回执不释放设备（下一炉 claim 409，occupiedNow=true），完工后才释放
  8. 三工序订单全流程推进，核对履历 historyNo 独立、订单 100%
  9. 核对炉管占用、异常待办、Swagger/OpenAPI 可访问、角色边界 401/403

用法：
  python3 e2e-verify.py                 # 默认 http://127.0.0.1:8080
  FAB_BASE=http://host:8080 python3 e2e-verify.py
脚本可重复执行：每次用时间戳后缀创建全新炉管/批次，避免历史数据干扰。
"""
import json
import os
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

BASE = os.environ.get("FAB_BASE", "http://127.0.0.1:8080").rstrip("/")
CST = timezone(timedelta(hours=8))
SFX = datetime.now().strftime("%m%d%H%M%S")
DAY3 = (datetime.now(CST) + timedelta(days=3)).replace(hour=0, minute=0, second=0, microsecond=0)

PASS = 0
FAIL = 0
FAILURES = []
EVIDENCE = []


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  \033[32m[PASS]\033[0m {name}")
    else:
        FAIL += 1
        FAILURES.append((name, detail))
        print(f"  \033[31m[FAIL]\033[0m {name}  {detail}")


def evidence(line):
    EVIDENCE.append(line)
    print(f"  \033[36m[EVIDENCE]\033[0m {line}")


def iso(dt):
    return dt.isoformat()


def call(method, path, token=None, body=None, timeout=30):
    url = BASE + path
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            obj = json.loads(raw)
        except Exception:
            obj = {"raw": raw}
        return e.code, obj
    except Exception as e:  # 连接错误等
        return 0, {"errorCode": "TRANSPORT_ERROR", "message": repr(e)}


def login(username, password):
    st, d = call("POST", "/api/auth/login", body={"username": username, "password": password})
    assert st == 200 and d.get("token"), f"登录 {username} 失败: {st} {d}"
    return d["token"]


def create_furnace(tok, code_suffix, cap=25, recipes=("OX20",)):
    no = f"F-E2E-{code_suffix}-{SFX}"
    st, d = call("POST", "/api/master/furnaces", tok,
                 {"furnaceNo": no, "name": no, "capacityWafers": cap,
                  "supportedRecipes": list(recipes)})
    assert st == 200, f"建炉管失败 {st} {d}"
    return no


def create_lot(tok, tag, when, wait, wafers=5, recipe="OX20", order_no=None, route_no=None):
    no = f"L-{tag}-{SFX}"
    body = {"lotNo": no, "waferCount": wafers, "recipeCode": recipe,
            "prevActualEndAt": iso(when), "waitLimitMinutes": wait}
    if order_no:
        body["orderNo"] = order_no
    if route_no:
        body["routeNo"] = route_no
    st, d = call("POST", "/api/master/lots", tok, body)
    assert st == 200, f"建批次失败 {st} {d}"
    return no


def confirm_one(tok, furnace, start, lots):
    return call("POST", "/api/scheduling/confirmations", tok,
                {"runs": [{"furnaceNo": furnace, "plannedStart": iso(start), "lotNos": lots}]})


def parallel2(fn1, fn2):
    barrier = threading.Barrier(2)

    def wrap(fn):
        barrier.wait()
        return fn()

    with ThreadPoolExecutor(max_workers=2) as ex:
        f1 = ex.submit(wrap, fn1)
        f2 = ex.submit(wrap, fn2)
        return f1.result(timeout=30), f2.result(timeout=30)


def todo_types(tok, status="OPEN"):
    st, d = call("GET", f"/api/todos?status={status}", tok)
    assert st == 200
    return d


def todo_types_all(tok):
    return todo_types(tok, "ALL")


def has_todo(todos, typ, ref_contains=None):
    for t in todos:
        if t.get("type") != typ:
            continue
        if ref_contains and ref_contains not in json.dumps(t, ensure_ascii=False):
            continue
        return True
    return False


def main():
    print(f"== 目标服务 {BASE}  唯一后缀 {SFX} ==")

    # ------------------------------------------------------------ 0. 认证/角色边界
    print("\n[0] 认证与角色边界")
    st, _ = call("GET", "/api/lots")
    check("无 token 访问 /api/lots 返回 401", st == 401, f"status={st}")

    sch = login("scheduler", "scheduler123")
    sch2 = login("scheduler2", "scheduler123")
    op = login("operator", "operator123")
    qa = login("quality", "quality123")
    admin = login("admin", "admin123")
    check("五个测试账号均可登录（含第二位调度 scheduler2）",
          all([sch, sch2, op, qa, admin]))

    st, d = call("POST", "/api/scheduling/trials", op, {"lotNos": ["LOT-A"]})
    check("机台角色调用调度试排被拒 403", st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN",
          f"{st} {d.get('errorCode')}")
    st, d = call("POST", "/api/quality/lots/LOT-A/freeze", sch, {"reason": "x"})
    check("调度角色调用质量冻结被拒 403", st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN",
          f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ 1. 题目小样例
    print("\n[1] 小样例：容量25/20分钟，A=10片(09:00,最晚09:08) B=10片(09:06,最晚09:20)")
    asof = "2026-11-26T08:00:00+08:00"
    st, imm = call("POST", "/api/scheduling/trials", sch,
                   {"furnaceNo": "F-OX-25", "lotNos": ["LOT-A", "LOT-B"],
                    "mode": "IMMEDIATE", "asOf": asof})
    check("IMMEDIATE 试排成功", st == 200 and len(imm.get("proposals", [])) == 2, f"{st}")
    if st == 200 and len(imm.get("proposals", [])) == 2:
        p1, p2 = imm["proposals"]
        check("立即开 A：09:00-09:20 仅 A",
              p1["plannedStart"].startswith("2026-11-27T09:00")
              and p1["plannedEnd"].startswith("2026-11-27T09:20")
              and [x["lotNo"] for x in p1["lots"]] == ["LOT-A"], json.dumps(p1)[:200])
        check("再开 B：09:20-09:40，B 等候余量 0",
              p2["plannedStart"].startswith("2026-11-27T09:20")
              and p2["plannedEnd"].startswith("2026-11-27T09:40")
              and [x["lotNo"] for x in p2["lots"]] == ["LOT-B"]
              and p2["lots"][0]["waitMarginMinutes"] == 0, json.dumps(p2)[:200])
        evidence("IMMEDIATE => A 09:00~09:20(margin8), B 09:20~09:40(margin0)，两炉")

    st, wait = call("POST", "/api/scheduling/trials", sch,
                    {"furnaceNo": "F-OX-25", "lotNos": ["LOT-A", "LOT-B"],
                     "mode": "WAIT_COMPATIBLE", "asOf": asof})
    p = wait.get("proposals", [{}])[0]
    check("WAIT_COMPATIBLE 合成一炉：09:06-09:26 A+B",
          st == 200 and len(wait.get("proposals", [])) == 1
          and p.get("plannedStart", "").startswith("2026-11-27T09:06")
          and p.get("plannedEnd", "").startswith("2026-11-27T09:26")
          and [x["lotNo"] for x in p.get("lots", [])] == ["LOT-A", "LOT-B"],
          json.dumps(wait)[:300])
    margins = {x["lotNo"]: x["waitMarginMinutes"] for x in p.get("lots", [])}
    check("合炉余量 A=2 分钟、B=14 分钟", margins == {"LOT-A": 2, "LOT-B": 14}, str(margins))
    evidence("WAIT_COMPATIBLE => A+B 09:06~09:26 同炉，margin A=2 B=14，一炉")

    # B 09:09 才就绪：不能牺牲 A 的 09:08 截止
    f_late = create_furnace(admin, "LATE")
    la = create_lot(sch, "LA", datetime(2026, 11, 27, 9, 0, tzinfo=CST), 8)
    lb_body = {"lotNo": f"L-LB-{SFX}", "waferCount": 10, "recipeCode": "OX20",
               "prevActualEndAt": "2026-11-27T09:09:00+08:00", "waitLimitMinutes": 11}
    call("POST", "/api/master/lots", sch, lb_body)
    lb = lb_body["lotNo"]
    st, late = call("POST", "/api/scheduling/trials", sch,
                    {"furnaceNo": f_late, "lotNos": [la, lb], "mode": "WAIT_COMPATIBLE",
                     "asOf": "2026-11-26T08:00:00+08:00"})
    props = late.get("proposals", [])
    merged = any({la, lb}.issubset({x["lotNo"] for x in pp.get("lots", [])}) for pp in props)
    first_lots = [x["lotNo"] for x in props[0]["lots"]] if props else []
    check("B 09:09 就绪时不为凑炉牺牲 A 截止：无 A+B 合炉，首炉仅 A 且 09:00 开",
          st == 200 and not merged and first_lots == [la]
          and props[0]["plannedStart"].startswith("2026-11-27T09:00"),
          json.dumps([[x["lotNo"] for x in pp["lots"]] for pp in props], ensure_ascii=False))
    evidence("迟到 B(09:09) 场景：A 仍 09:00 单独开，未突破 09:08 截止")

    # ------------------------------------------------------------ 2. 两调度抢同一炉时段
    print("\n[2] 两位调度争抢同一炉时段（并发确认）")
    f_race = create_furnace(admin, "RACE")
    t_race = DAY3.replace(hour=10)
    r1 = create_lot(sch, "R1", t_race - timedelta(hours=1), 180)
    r2 = create_lot(sch, "R2", t_race - timedelta(hours=1), 180)
    (s1, d1), (s2, d2) = parallel2(
        lambda: confirm_one(sch, f_race, t_race, [r1]),
        lambda: confirm_one(sch2, f_race, t_race, [r2]))
    statuses = sorted([s1, s2])
    bodies = [d1, d2]
    winner = next((d for s, d in [(s1, d1), (s2, d2)] if s == 200 and d.get("confirmed")), None)
    loser = next((d for s, d in [(s1, d1), (s2, d2)] if s == 409), None)
    check("并发两确认：恰好一个 200、一个 409", statuses == [200, 409], f"statuses={statuses}")
    check("失败方错误码 FURNACE_SLOT_CONFLICT",
          loser is not None and loser.get("errorCode") == "FURNACE_SLOT_CONFLICT",
          str(loser)[:200])
    race_run = winner["runNos"][0] if winner else None
    race_from = urllib.parse.quote(iso(DAY3 - timedelta(days=1)), safe="")
    race_to = urllib.parse.quote(iso(DAY3 + timedelta(days=1)), safe="")
    st, occ = call("GET", f"/api/furnaces/{f_race}/occupancy?from={race_from}&to={race_to}", sch)
    run_ivs = [i for i in occ.get("intervals", []) if i["type"] == "RUN"]
    check("炉管占用中该时段只有一个炉次", len(run_ivs) == 1, f"run intervals={len(run_ivs)}")
    todos = todo_types(sch)
    check("生成 FURNACE_SLOT_CONFLICT 异常待办", has_todo(todos, "FURNACE_SLOT_CONFLICT", f_race))
    evidence(f"争抢结果：炉次 {race_run} 确认成功，另一调度收到 409 FURNACE_SLOT_CONFLICT，待办已生成")

    # ------------------------------------------------------------ 3. 一批装两炉
    print("\n[3] 一个批次并发被装进两台炉")
    f_d1 = create_furnace(admin, "DB1")
    f_d2 = create_furnace(admin, "DB2")
    t_dbl = DAY3.replace(hour=13)
    dbl = create_lot(sch, "DBL", t_dbl - timedelta(hours=1), 180, wafers=8)
    (s1, d1), (s2, d2) = parallel2(
        lambda: confirm_one(sch, f_d1, t_dbl, [dbl]),
        lambda: confirm_one(sch2, f_d2, t_dbl, [dbl]))
    statuses = sorted([s1, s2])
    loser = next((d for s, d in [(s1, d1), (s2, d2)] if s == 409), None)
    check("同批并发两确认：恰好一个成功一个 409", statuses == [200, 409], f"statuses={statuses}")
    check("失败方错误码 LOT_DOUBLE_BOOKED",
          loser is not None and loser.get("errorCode") == "LOT_DOUBLE_BOOKED", str(loser)[:200])
    st, lotd = call("GET", f"/api/lots/{dbl}", sch)
    check("批次最终状态 CONFIRMED（只属于一炉）", lotd.get("dispatchStatus") == "CONFIRMED",
          lotd.get("dispatchStatus"))
    st, d3 = confirm_one(sch, f_d2, t_dbl + timedelta(hours=2), [dbl])
    check("再次尝试把该批装进另一炉仍被拒绝", st == 409
          and d3.get("errorCode") == "LOT_DOUBLE_BOOKED", f"{st} {d3.get('errorCode')}")
    todos = todo_types(sch)
    check("生成 LOT_DOUBLE_BOOKED 异常待办", has_todo(todos, "LOT_DOUBLE_BOOKED", dbl))
    evidence(f"批次 {dbl} 仅绑定一台炉；并发与串行二次装炉均被 LOT_DOUBLE_BOOKED 拒绝")

    # ------------------------------------------------------------ 4. 开工重传 + 不完工不释放
    print("\n[4] 开工回执重传 / 缺完工回执不释放设备")
    f_life = create_furnace(admin, "LIFE")
    t_life = DAY3.replace(hour=14)
    l4 = create_lot(sch, "L4", t_life - timedelta(hours=1), 240)
    l5 = create_lot(sch, "L5", t_life - timedelta(hours=1), 240)
    st, d = confirm_one(sch, f_life, t_life, [l4])
    run1 = d.get("runNos", [None])[0]
    check("炉次1确认成功", st == 200 and run1, f"{st} {d}")
    st, d = call("POST", f"/api/equipment/runs/{run1}/claim", op, {})
    check("设备领取炉次1", st == 200 and d.get("duplicate") is False, f"{st} {d}")
    start_past = (datetime.now(CST) - timedelta(minutes=25)).replace(microsecond=0)
    rcpt_s1 = f"RCS-{SFX}-1"
    st, d = call("POST", f"/api/equipment/runs/{run1}/start", op,
                 {"receiptNo": rcpt_s1, "actualStartAt": iso(start_past)})
    check("首次开工回执成功", st == 200 and d.get("duplicate") is False, f"{st} {str(d)[:200]}")
    st, d = call("POST", f"/api/equipment/runs/{run1}/start", op, {"receiptNo": rcpt_s1})
    check("相同开工回执重传：200 且 duplicate=true", st == 200 and d.get("duplicate") is True,
          f"{st} {str(d)[:200]}")
    st, hist = call("GET", f"/api/lots/{l4}/history", op)
    start_rows = [h for h in hist if h.get("startReceiptNo") == rcpt_s1]
    check("重传未产生第二条开工记录（履历中该回执仅 1 行）", len(start_rows) == 1,
          f"rows={len(start_rows)}")
    st, d = call("POST", f"/api/equipment/runs/{run1}/start", op, {"receiptNo": rcpt_s1 + "-OTHER"})
    check("不同回执号再次开工被拒 409 RUN_ALREADY_STARTED",
          st == 409 and d.get("errorCode") == "RUN_ALREADY_STARTED", f"{st} {d.get('errorCode')}")

    st, d = confirm_one(sch, f_life, t_life + timedelta(hours=1), [l5])
    run2 = d.get("runNos", [None])[0]
    st, d = call("POST", f"/api/equipment/runs/{run2}/claim", op, {})
    check("上一炉已过计划结束但无完工回执：领取下一炉被拒 FURNACE_STILL_OCCUPIED",
          st == 409 and d.get("errorCode") == "FURNACE_STILL_OCCUPIED", f"{st} {d.get('errorCode')}")
    st, occ = call("GET", f"/api/furnaces/{f_life}/occupancy", op)
    check("占用视图 occupiedNow=true 且指向未完工炉次",
          occ.get("occupiedNow") is True and occ.get("currentRunNo") == run1, str(occ)[:200])
    todos = todo_types(sch)
    check("生成 EQUIPMENT_NOT_RELEASED 待办", has_todo(todos, "EQUIPMENT_NOT_RELEASED", run1))

    end1 = start_past + timedelta(minutes=20)
    st, d = call("POST", f"/api/equipment/runs/{run1}/complete", op,
                 {"receiptNo": f"RCC-{SFX}-1", "actualEndAt": iso(end1)})
    check("炉次1完工回执成功并释放设备", st == 200 and d.get("duplicate") is False, f"{st} {str(d)[:200]}")
    st, d = call("POST", f"/api/equipment/runs/{run1}/complete", op,
                 {"receiptNo": f"RCC-{SFX}-1", "actualEndAt": iso(end1)})
    check("相同完工回执重传 duplicate=true", st == 200 and d.get("duplicate") is True, f"{st}")
    st, occ = call("GET", f"/api/furnaces/{f_life}/occupancy", op)
    check("完工后 occupiedNow=false", occ.get("occupiedNow") is False, str(occ.get("occupiedNow")))
    st, d = call("POST", f"/api/equipment/runs/{run2}/claim", op, {})
    check("设备释放后可领取炉次2", st == 200, f"{st} {str(d)[:200]}")
    evidence("开工回执重传幂等；无完工回执时即使过了计划结束时刻仍 occupiedNow，下一炉 claim 被拒")

    # ------------------------------------------------------------ 5. 质量暂停 + 返工
    print("\n[5] 运行中质量暂停 / 处置 / 同名返工履历")
    st, d = call("POST", f"/api/equipment/runs/{run2}/start", op,
                 {"receiptNo": f"RCS-{SFX}-2"})
    check("炉次2开工", st == 200, f"{st} {str(d)[:200]}")
    st, d = call("POST", f"/api/quality/lots/{l5}/pause", qa, {"reason": "颗粒异常，暂停待判"})
    hold = d.get("holdNo")
    check("质量暂停成功并生成 HOLD 单", st == 200 and hold, f"{st} {d}")
    st, d = call("GET", f"/api/lots/{l5}", qa)
    check("批次状态 PAUSED_HELD", d.get("dispatchStatus") == "PAUSED_HELD", d.get("dispatchStatus"))
    st, ready_lots = call("GET", "/api/lots?dispatchStatus=READY", sch)
    check("暂停批次不出现在可派工(READY)列表", l5 not in [x["lotNo"] for x in ready_lots])
    st, d = call("POST", f"/api/equipment/runs/{run2}/complete", op,
                 {"receiptNo": f"RCC-{SFX}-2"})
    check("未质量处置时完工被拒 QUALITY_DISPOSITION_PENDING",
          st == 409 and d.get("errorCode") == "QUALITY_DISPOSITION_PENDING", f"{st} {d.get('errorCode')}")
    st, d = call("POST", f"/api/quality/holds/{hold}/disposition", qa,
                 {"decision": "REWORK", "note": "打磨后返工本工序"})
    check("质量处置 REWORK 成功", st == 200 and d.get("decision") == "REWORK", f"{st} {str(d)[:200]}")
    st, d = call("POST", f"/api/equipment/runs/{run2}/complete", op,
                 {"receiptNo": f"RCC-{SFX}-2"})
    check("处置后完工成功", st == 200, f"{st} {str(d)[:200]}")
    st, lotd = call("GET", f"/api/lots/{l5}", sch)
    check("返工后批次仍停留在 seq=10 且 READY，reworkCount=1",
          lotd.get("currentStepSeq") == 10 and lotd.get("dispatchStatus") == "READY"
          and lotd.get("reworkCount") == 1, str({k: lotd.get(k) for k in
                                                ("currentStepSeq", "dispatchStatus", "reworkCount")}))
    st, hist = call("GET", f"/api/lots/{l5}/history", sch)
    seq10 = [h for h in hist if h["stepSeq"] == 10]
    rework_rows = [h for h in seq10 if h.get("rework") is True and h["status"] == "ENTERED"]
    check("同一工序存在两条独立 historyNo，且新行为 rework=true/ENTERED",
          len({h["historyNo"] for h in seq10}) >= 2 and len(rework_rows) == 1,
          json.dumps([(h["historyNo"], h["status"], h["rework"]) for h in seq10], ensure_ascii=False))
    todos_all = todo_types_all(qa)
    check("生成 LOT_PAUSED_IN_FURNACE 异常待办（处置后自动 RESOLVED）",
          has_todo(todos_all, "LOT_PAUSED_IN_FURNACE", l5))
    evidence(f"暂停批 {l5} 保留炉内、不可再派工；REWORK 后生成新履历 {rework_rows[0]['historyNo'] if rework_rows else '?'}")

    # ------------------------------------------------------------ 6. 订单三工序进度
    print("\n[6] 订单工艺路线推进与订单进度")
    order_no = f"MO-E2E-{SFX}"
    route_no = f"RT-E2E-{SFX}"
    st, od = call("POST", "/api/master/orders", sch, {
        "orderNo": order_no, "productCode": "P-E2E", "productName": "端到端验证订单",
        "totalWafers": 5, "routeNo": route_no, "routeName": "三工序(含两次同名氧化)",
        "steps": [
            {"seq": 10, "stepCode": "OX1", "stepName": "氧化", "requiredRecipeCode": "OX20",
             "waitLimitMinutes": 120},
            {"seq": 20, "stepCode": "AN1", "stepName": "退火", "requiredRecipeCode": "ANN30",
             "waitLimitMinutes": 240},
            {"seq": 30, "stepCode": "OX2", "stepName": "氧化", "requiredRecipeCode": "OX20",
             "waitLimitMinutes": 240},
        ]})
    check("三工序订单创建成功", st == 200, f"{st} {od}")
    olot = create_lot(sch, "ORD", DAY3.replace(hour=8), 2880, wafers=5,
                      order_no=order_no, route_no=route_no)
    f_ann = create_furnace(admin, "ANN", cap=75, recipes=("ANN30",))

    def run_full_step(furnace, start, lot, tag, dur_min):
        st, d = confirm_one(sch, furnace, start, [lot])
        rn = d.get("runNos", [None])[0]
        assert st == 200, f"confirm {tag}: {st} {d}"
        assert call("POST", f"/api/equipment/runs/{rn}/claim", op, {})[0] == 200
        assert call("POST", f"/api/equipment/runs/{rn}/start", op,
                    {"receiptNo": f"RS-{tag}-{SFX}", "actualStartAt": iso(start)})[0] == 200
        end = start + timedelta(minutes=dur_min)
        st, d = call("POST", f"/api/equipment/runs/{rn}/complete", op,
                     {"receiptNo": f"RC-{tag}-{SFX}", "actualEndAt": iso(end)})
        assert st == 200, f"complete {tag}: {st} {d}"
        return rn

    run_full_step(f_life, DAY3.replace(hour=16), olot, "S1", 20)
    st, lotd = call("GET", f"/api/lots/{olot}", sch)
    check("工序1完工后推进到 seq=20(退火)", lotd.get("currentStepSeq") == 20
          and lotd.get("requiredRecipeCode") == "ANN30", str(lotd.get("currentStepSeq")))
    run_full_step(f_ann, DAY3.replace(hour=17), olot, "S2", 30)
    st, lotd = call("GET", f"/api/lots/{olot}", sch)
    check("工序2完工后推进到 seq=30(氧化)", lotd.get("currentStepSeq") == 30,
          str(lotd.get("currentStepSeq")))
    run_full_step(f_life, DAY3.replace(hour=18), olot, "S3", 20)
    st, prog = call("GET", f"/api/orders/{order_no}/progress", sch)
    check("末工序完工：批次 COMPLETED、订单 COMPLETED、进度 100",
          prog.get("status") == "COMPLETED" and prog.get("progressPct") == 100
          and prog["lots"][0]["completedDistinctSteps"] == 3,
          json.dumps({k: prog.get(k) for k in ("status", "progressPct")}, ensure_ascii=False))
    st, hist = call("GET", f"/api/lots/{olot}/history", sch)
    entered = [h for h in hist if h["status"] == "ENTERED" or True]
    seq_rows = {}
    for h in hist:
        seq_rows.setdefault(h["stepSeq"], []).append(h)
    names10 = {h["stepName"] for h in seq_rows.get(10, [])}
    names30 = {h["stepName"] for h in seq_rows.get(30, [])}
    check("seq10 与 seq30 是同名“氧化”，但 historyNo/工序序号不同，不是重复回执",
          names10 == {"氧化"} and names30 == {"氧化"}
          and seq_rows[10][0]["historyNo"] != seq_rows[30][0]["historyNo"]
          and seq_rows[10][0]["stepSeq"] != seq_rows[30][0]["stepSeq"],
          f"{names10} {names30}")
    evidence(f"订单 {order_no} 全工序完成，进度 100%；履历 {len(hist)} 行，每步独立 historyNo")

    # ------------------------------------------------------------ 7. 维护在试排后生效
    print("\n[7] 维护在试排后生效（确认拦截 + 确认后新增则开工旧指令拒绝）")
    f_mt = create_furnace(admin, "MT")
    mt0 = (DAY3 + timedelta(days=1)).replace(hour=9, minute=0)
    m1 = create_lot(sch, "M1", mt0, 120, wafers=6)
    st, tr = call("POST", "/api/scheduling/trials", sch,
                  {"furnaceNo": f_mt, "lotNos": [m1], "mode": "IMMEDIATE"})
    check("维护前试排给出 09:00 建议炉次",
          st == 200 and tr["proposals"][0]["plannedStart"].startswith(mt0.strftime("%Y-%m-%dT09:00")),
          str(st))
    st, d = call("POST", "/api/maintenances", sch, {
        "furnaceNo": f_mt, "startAt": iso(mt0 + timedelta(minutes=5)),
        "endAt": iso(mt0 + timedelta(minutes=40)), "reason": "试排后新增保养"})
    check("维护窗创建成功", st == 200, f"{st} {d}")
    st, d = confirm_one(sch, f_mt, mt0, [m1])
    check("试排后维护生效：确认被拒 MAINTENANCE_CONFLICT",
          st == 409 and d.get("errorCode") == "MAINTENANCE_CONFLICT", f"{st} {d.get('errorCode')}")

    mt1 = mt0.replace(hour=13)
    m2 = create_lot(sch, "M2", mt1, 120, wafers=6)
    st, d = confirm_one(sch, f_mt, mt1, [m2])
    run_m = d.get("runNos", [None])[0]
    check("13:00 炉次在维护前确认成功", st == 200 and run_m, f"{st} {d}")
    st, d = call("POST", "/api/maintenances", sch, {
        "furnaceNo": f_mt, "startAt": iso(mt1), "endAt": iso(mt1 + timedelta(minutes=40)),
        "reason": "确认到开工之间插入的维修"})
    check("确认后再建维护窗成功（炉管资格版本提升）", st == 200, f"{st} {d}")
    call("POST", f"/api/equipment/runs/{run_m}/claim", op, {})
    st, d = call("POST", f"/api/equipment/runs/{run_m}/start", op, {"receiptNo": f"RCS-MT-{SFX}"})
    check("开工旧指令被拒（MAINTENANCE_CHANGED/STALE_INSTRUCTION）",
          st == 409 and d.get("errorCode") in ("MAINTENANCE_CHANGED", "STALE_INSTRUCTION"),
          f"{st} {d.get('errorCode')}")
    st, rd = call("GET", f"/api/scheduling/runs/{run_m}", sch)
    st2, m2d = call("GET", f"/api/lots/{m2}", sch)
    check("旧炉次 INVALIDATED 且批次释放回 READY",
          rd.get("status") == "INVALIDATED" and m2d.get("dispatchStatus") == "READY",
          f"{rd.get('status')}/{m2d.get('dispatchStatus')}")
    todos = todo_types(sch)
    check("生成 STALE_INSTRUCTION 异常待办", has_todo(todos, "STALE_INSTRUCTION", run_m))
    evidence(f"试排后维护 -> 确认 MAINTENANCE_CONFLICT；确认后维护 -> 开工拒绝、{run_m} INVALIDATED")

    # ------------------------------------------------------------ 8. 跨日等候窗口
    print("\n[8] 跨日等候窗口（23:50 就绪，截止次日 00:20）")
    f_night = create_furnace(admin, "NGT")
    night = (DAY3 + timedelta(days=2)).replace(hour=23, minute=50)
    n1 = create_lot(sch, "N1", night, 30, wafers=10)
    n2 = create_lot(sch, "N2", night.replace(minute=58), 40, wafers=10)
    st, nt = call("POST", "/api/scheduling/trials", sch,
                  {"furnaceNo": f_night, "lotNos": [n1, n2], "mode": "WAIT_COMPATIBLE",
                   "asOf": iso(night.replace(hour=20))})
    props = nt.get("proposals", [])
    np = props[0] if props else {}
    check("跨日合炉：23:58 开、次日 00:18 结束，一批装",
          len(props) == 1 and np.get("plannedStart", "").endswith("T23:58:00+08:00")
          and np.get("plannedEnd", "").startswith((night + timedelta(days=1)).strftime("%Y-%m-%dT00:18")),
          json.dumps([(p["plannedStart"], p["plannedEnd"]) for p in props]))
    nm = {x["lotNo"]: x["waitMarginMinutes"] for x in np.get("lots", [])}
    check("跨日余量计算正确：N1=22, N2=40", nm == {n1: 22, n2: 40}, str(nm))
    # 整份试排直接确认，验证带时区时间落库/回读仍跨日
    st, cd = call("POST", "/api/scheduling/confirmations", sch, {"trialNo": nt["trialNo"]})
    check("跨日试排可凭 trialNo 整份确认", st == 200 and cd.get("confirmed"), f"{st} {str(cd)[:200]}")
    if st == 200:
        rn = cd["runNos"][0]
        st, rd = call("GET", f"/api/scheduling/runs/{rn}", sch)

        def parse_ts(s):
            return datetime.fromisoformat(s.replace("Z", "+00:00"))

        rs, re_ = parse_ts(rd["plannedStart"]), parse_ts(rd["plannedEnd"])
        check("已确认炉次保持 23:58->次日00:18",
              (rs.hour, rs.minute) == (23, 58)
              and re_.date() == (night + timedelta(days=1)).date()
              and (re_.hour, re_.minute) == (0, 18),
              f'{rd["plannedStart"]} ~ {rd["plannedEnd"]}')

    # 不能为等跨日兼容批而突破截止（错开一晚，避免与上面已确认炉次同一日历）
    night2 = night + timedelta(days=1)
    n3 = create_lot(sch, "N3", night2, 18, wafers=10)
    n4 = create_lot(sch, "N4", night2.replace(hour=0, minute=9) + timedelta(days=1), 30, wafers=10)
    st, nt2 = call("POST", "/api/scheduling/trials", sch,
                   {"furnaceNo": f_night, "lotNos": [n3, n4], "mode": "WAIT_COMPATIBLE",
                    "asOf": iso(night2.replace(hour=20))})
    p2 = nt2.get("proposals", [])
    merged_n = any({n3, n4}.issubset({x["lotNo"] for x in pp.get("lots", [])}) for pp in p2)
    check("跨日场景同样不牺牲截止：N3 23:50 单独开，不与 00:09 就绪的 N4 合炉",
          not merged_n and [x["lotNo"] for x in p2[0]["lots"]] == [n3]
          and parse_ts(p2[0]["plannedStart"]).strftime("%H:%M") == "23:50",
          json.dumps([[x["lotNo"] for x in pp["lots"]] for pp in p2], ensure_ascii=False))
    evidence("跨日窗口计算/确认/回读正确；等不到的兼容批不会突破最早截止")

    # ------------------------------------------------------------ 9. OpenAPI / 看板 / 待办总览
    print("\n[9] OpenAPI/Swagger 与待办总览")
    st, api = call("GET", "/v3/api-docs")
    check("OpenAPI 3 文档 /v3/api-docs 可匿名访问", st == 200
          and str(api.get("openapi", "")).startswith("3."), f"status={st}")
    try:
        with urllib.request.urlopen(BASE + "/swagger-ui/index.html", timeout=10) as r:
            sw = r.status
    except urllib.error.HTTPError as e:
        sw = e.code
    check("Swagger UI /swagger-ui/index.html 可访问", sw == 200, f"status={sw}")

    st, dash = call("GET", "/api/dashboard", sch)
    check("看板可查询", st == 200 and "openTodos" in dash, f"{st} {dash}")
    todos = todo_types_all(admin)
    wanted = ["FURNACE_SLOT_CONFLICT", "LOT_DOUBLE_BOOKED", "STALE_INSTRUCTION",
              "LOT_PAUSED_IN_FURNACE", "EQUIPMENT_NOT_RELEASED"]
    present = {t: any(x.get("type") == t for x in todos) for t in wanted}
    check("五类关键异常待办均有留痕（含已自动关闭）", all(present.values()),
          json.dumps(present, ensure_ascii=False))
    open_todos = [t for t in todos if t.get("status") == "OPEN"]
    print("\n  -- 当前 OPEN 异常待办（最多展示 12 条）--")
    for t in open_todos[:12]:
        print(f"   * {t.get('todoNo')} [{t.get('type')}] {t.get('title')} -> {t.get('refNo')}")

    print("\n================ 验证结论 ================")
    for e in EVIDENCE:
        print("  - " + e)
    print(f"\n断言通过 {PASS}，失败 {FAIL}")
    if FAIL:
        print("失败项：")
        for n, d in FAILURES:
            print(f"  - {n} | {d}")
        sys.exit(1)
    print("ALL E2E CHECKS PASSED")


if __name__ == "__main__":
    main()
