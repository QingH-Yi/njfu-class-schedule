"""Native-only task forms. Never accept an action or confirmation from chat."""
import json
from copy import deepcopy
import re
import time
import uuid
from njfu_mcp.errors import InvalidArgumentError
from njfu_mcp.adapters.jwxt import validate_safe_jwxt_path

APPLY = "njfu_zhxg_leave_apply"
LEAVE = "njfu_zhxg_leave_action"
BOOK = "njfu_lib_action"
COURT = "njfu_badminton_action"
BUS = "njfu_bus_action"
WRITES = {APPLY, LEAVE, BOOK, COURT, BUS}
# One short-lived, single-use approval per process. CampusRuntime serializes calls.
_pending = None


def invalidate():
    global _pending
    _pending = None


def options(c, kind, date):
    rows = []

    def add(label, **fields):
        if all(v is not None and v != "" for v in fields.values()):
            rows.append({"label": label, "values": fields})

    if kind in ("leave", "extend", "draft"):
        for r in c.call("njfu_zhxg_leave_list", status="draft" if kind=="draft" else "all",
                        pageSize=100, includeNotifications=False)["leaves"]:
            add(f"{r['startTime']} 至 {r['endTime']} · {r['auditStatus']} {r['reportBackStatus']}",
                **{("extendLeaveId" if kind == "extend" else "leaveId"): r.get("leaveId")})
    elif kind in ("renew", "cancel_request"):
        renew = kind == "renew"
        for r in c.call("njfu_lib_loans", kind="current" if renew else "requests", limit=50)["items"]:
            if renew:
                add(f"《{r['title']}》应还 {r['dueDate']}", loanIds=[int(r["loanId"])])
            else:
                add(f"《{r['title']}》{r['status']}", requestId=int(r["requestId"]))
    elif kind in ("regular", "friday_free"):
        data = c.call("njfu_bus_schedules", mode=kind, date=date)
        for direction, times in data["schedules"].items():
            for departure in times:
                add(f"{direction} · {departure}", direction=direction, departureTime=departure)
        if data.get("seats"):
            return {"items": rows, "note": "座位号范围  " + "、".join(map(str, data["seats"]))}
    elif kind == "rides":
        data = c.call("njfu_bus_records", scope="all", limit=50)
        for key, mode, label in (("regularBookings","regular","常规"), ("fridayFreeBookings","friday_free","周五免费")):
            for r in data[key]:
                if r:
                    add(f"{label} · {r['date']} {r['departureTime']} {r['direction']} {r.get('seatNo','')}",
                        recordId=r.get("recordId"), mode=mode)
    elif kind in ("book", "join_waitlist"):
        data = c.call("njfu_badminton_grid", date=date, onlyAvailable=kind == "book")
        for r in data["courts"]:
            for slot in r["slots"]:
                if kind == "join_waitlist" and slot["status"] == "AVAILABLE":
                    continue
                period = f"{slot['startTime'][:5]}-{slot['endTime'][:5]}"
                add(f"{r['name']} · {period}", courtId=r["courtId"], slots=[period])
    elif kind in ("bookings", "waitlist"):
        key = "bookingId" if kind == "bookings" else "waitlistId"
        for r in c.call("njfu_badminton_status", limit=50)[kind]:
            ident = r.get(key) or r.get("id")
            if ident:
                label = " ".join(str(r[k]) for k in ("courtName","bookDate","date","startTime","endTime","status") if r.get(k))
                add(f"{label} · 编号 {ident}", **{key: int(ident)})
    elif kind == "modules":
        for r in c.call("njfu_jw_modules")["modules"]:
            path = r["path"]
            if re.fullmatch(r"/jsxsd/[\w/.-]+", path):
                try:
                    validate_safe_jwxt_path(path)
                except InvalidArgumentError:
                    continue
                add(r["name"], path=path)
    else:
        raise InvalidArgumentError("请选择办理事项。")
    return {"items": rows}


def task(c, req):
    global _pending
    from campus_agent import Notice, Reconnect
    if not c.authorized:
        raise Reconnect("请先登录校园账号。")
    stage = req["stage"]
    if stage == "options":
        invalidate()
        return options(c, req["kind"], req.get("date", ""))
    if stage == "page":
        path = req["path"]
        if not re.fullmatch(r"/jsxsd/[\w/.-]+", path):
            raise Notice("仅支持校内教务查询路径。")
        page = c.call("njfu_jw_page", path=path)
        text = re.sub(r"[\w.+-]+@[\w.-]+|\d{7,}[Xx]?", "******", page["text"])
        return {"message": (page["title"] + "\n" + text[:4000]).strip() or "网页没有可读内容。"}
    if stage == "refresh":
        result = c.call("njfu_refresh_login", service=req.get("service","jwxt"), force=False)
        return {"message": "已更新学校会话。" if result.get("ok") else "请重新登录校园账号。"}
    if stage == "commit":
        saved = _pending
        invalidate()
        if not saved or saved[0] != c.owner or saved[1] != req.get("ticket") or time.monotonic() >= saved[2]:
            raise Notice("确认已失效，请重新核对。")
        name, args = saved[3:]
        if name not in c.writes:
            raise Notice("当前服务不可用，请重新核对。")
        # A timeout or expired session after the POST must never replay the operation.
        c.server.service.auth.single_attempt = True
        try:
            result = c.server.call_tool(name, dict(args, dryRun=False))
            if result.get("dryRun") is False and (result.get("submitted") is True or result.get("executed") is True):
                status = (result.get("leave") or {}).get("auditStatus") or ""
                return {"message": "校方已接收本次操作。请到相关记录核对最终状态。" + status, "finished": True}
        except Exception:
            pass
        return {"message": "未能确认办理结果。请先查询校方记录，避免重复提交。", "finished": True}

    invalidate()
    name, args = req["tool"], deepcopy(req["args"])
    if stage != "preview" or name not in c.writes or "dryRun" in args:
        raise Notice("请从办理页面重新核对。")
    if name == APPLY and args.get("parentNotified") is not True:
        raise Notice("请本人确认家长知悉及安全承诺。")
    if name == BOOK and args.get("action") == "renew" and not args.get("loanIds"):
        raise Notice("请选择要续借的图书。")
    result = c.server.call_tool(name, dict(args, dryRun=True))
    preview = result.get("preview")
    if result.get("dryRun") is not True or not preview or result.get("submitted") or result.get("executed"):
        raise Notice("未能核对本次操作，请检查学校记录。")
    if name == APPLY and preview.get("leaveTypeCode"):
        args["leaveTypeCode"] = preview["leaveTypeCode"]
    if name == LEAVE:
        for key in ("returnTime", "reportBackId"):
            if preview.get(key):
                args[key] = preview[key]
    if name == COURT and args.get("action") == "cancel" and not preview.get("booking"):
        raise Notice("没有匹配的预约记录，请重新选择。")
    labels = {"destination":"目的地","reason":"事由","startTime":"开始","endTime":"结束","leaveType":"请假类型","durationDays":"天数","currentAuditStatus":"当前审核状态",
              "currentReportBackStatus":"销假状态","courtName":"场地","phone":"联系电话",
              "formTitle":"班车表单","returnTime":"返校时间"}
    lines = [f"{title}  {preview[k]}" for k,title in labels.items() if preview.get(k)]
    ticket = uuid.uuid4().hex
    _pending = (c.owner, ticket, time.monotonic()+180, name, args)
    return {"ticket": ticket, "message": "\n".join(lines)}


def run_task(c, req):
    from campus_agent import ERRORS, Notice
    from njfu_mcp.errors import NjfuError
    try:
        return json.dumps(task(c, req), ensure_ascii=False)
    except InvalidArgumentError as exc:
        if "自动获取默认" in exc.message and "phone" in exc.message:
            return "学校未返回默认号码，请在上方填写联系电话后重新核对。"
        return re.sub(r"[A-Za-z0-9_-]{20,}|\d{7,}", "******", exc.message[:240])
    except NjfuError as exc:
        return ERRORS.get(exc.kind, "暂时无法办理，请检查学校服务。")
    except Notice:
        raise
    except Exception:
        return "暂时无法核对，未确认结果前请先查询学校记录。"
