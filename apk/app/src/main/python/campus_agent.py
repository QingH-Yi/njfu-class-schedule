"""On-device NJFU agent. No listening socket, raw tool output or chat transcript."""
import datetime as dt
import hashlib
import json
import re
from dataclasses import replace
from pathlib import Path

import campus_tasks
from njfu_mcp.config import get_paths
from njfu_mcp.server import NjfuMcpServer

SLOTS = {"0102": "1–2", "0304": "3–4", "0506": "5–6", "0708": "7–8", "091011": "9–11"}
CAMPUSES = ("新庄", "白马", "淮安")
ERRORS = {
    "jwxt_session": "统一认证已签发票据，但教务未接受本次会话。请稍后刷新或打开官方教务核对，无需重复输入密码。诊断码 JW-SSO。",
    "jwxt_entry": "教务入口暂时无法打开。请稍后重试，或到学校教务首页核对。诊断码 JW-ENTRY。",
    "access_denied": "学校拒绝了本次访问，不能据此判断登录过期。请检查校园网、VPN 或在官方网页确认访问权限。",
    "academic_entry": "教务要求选择入口。请打开学校教务网页，选「进入首页」后查看；无需重复输入密码。",
    "exam_closed": "学校暂未开放本轮考试查询，请以教务通知为准。",
    "exam_header": "学校返回了考试表头，但没有明细。请切换学期或到官方教务核对批次，不能据此确定没有考试。诊断码 E3-H。",
    "selection_header": "学校返回了选课表头，但没有明细。若在查下学期选课，请切换学期。诊断码 S2-H。",
    "exam_schema": "未读到可识别的考试批次，不能判断为零场。可打开官方教务核对。诊断码 E2（批次）。",
    "exam_table": "已读到考试批次，但未识别到安排表。可打开官方教务核对。诊断码 E3（结果表）。",
    "selection_table": "教务已返回，但没有识别到选课结果表。请在官方页核对学期。诊断码 S2（结果表）。",
    "selection_no_table": "教务返回的页面没有选课表格。请打开官方教务核对查询入口。诊断码 S2-N。",
    "selection_dynamic": "选课列表需要在网页中加载。请在官方页查询后点「阅读本页结果」。诊断码 S2-D。",
    "selection_columns": "选课表的栏目与已知格式不同。请在官方页核对。诊断码 S2-C。",
    "selection_rows": "选课记录与表头无法逐列对应，未覆盖原记录。请在官方页核对。诊断码 S2-R。",
    "selection_closed": "学校提示选课结果查询暂未开放，请以教务通知为准。",
    "exam_json": "教务返回了考试数据，但字段与已知格式不同。请核对官方页。诊断码 E3-J。",
    "selection_json": "教务返回了选课数据，但字段与已知格式不同。请核对官方页。诊断码 S2-J。",
    "exam_pages": "考试列表分页未读完整，未覆盖原记录。诊断码 E3-P。",
    "selection_pages": "选课列表分页未读完整，未覆盖原记录。诊断码 S2-P。",
    "credential_invalid": "学号或密码不正确，请核对后再登录。",
    "missing_credential": "请先登录南林账号。",
    "challenge_required": "需要验证身份，请点「账号」登录并完成短信验证。",
    "auth_expired": "登录已过期，请点「账号」重新登录。",
    "circuit_open": "登录失败次数过多，请稍后再试。",
    "rate_limited": "查询过于频繁，请稍后再试。",
    "academic_busy": "教务查询排队或等待时间过长，未更新本次结果；请稍后再试。",
    "academic_cancelled": "正在处理校园账号，已停止此前教务查询；未更新本次结果。",
    "maintenance": "学校系统暂时不可用，请稍后再试。",
    "intranet_required": "请连上校园网或学校 VPN 后再查。",
    "network_error": "连接学校失败，请检查网络或校园 VPN。",
    "schema_changed": "学校页面格式有变化，暂时无法可靠读取结果。",
    "invalid_argument": "请检查输入的日期、时段或关键词。",
}


class Notice(Exception):
    """Only application-authored messages can reach the UI."""

class Reconnect(Notice):
    """Authentication expired. The UI can resume the pending request after sign-in."""

def performance(rows):
    """Compute only from grade points reported by the school, never estimate from scores."""
    total = weighted = 0.0
    for row in rows:
        try:
            credits = float(row["学分"])
            point = float(row.get("绩点", row.get("课程绩点")))
        except (ValueError, TypeError, KeyError):
            continue
        if 0 < credits <= 100 and 0 <= point <= 10:
            total += credits
            weighted += credits * point
    return {"credits": f"{total:g}" if total else "—", "gpa": f"{weighted / total:.2f}" if total else "—"}


def upcoming(rows, today):
    dates = []
    for row in rows:
        text = " ".join(str(v) for k, v in row.items() if any(word in k for word in ("时间", "日期", "考试日")))
        match = re.search(r"(20\d\d)\s*[年./-]\s*(\d{1,2})\s*[月./-]\s*(\d{1,2})", text)
        if not match:
            continue
        try:
            dates.append(dt.date(*map(int, match.groups())))
        except ValueError:
            continue
    if len(rows) != len(dates):
        return "—"
    return str(sum(day >= today for day in dates))


class Campus:
    def __init__(self, root, user, password, skill, reference):
        key = hashlib.sha256(user.encode()).hexdigest()
        paths = replace(get_paths(Path(root) / key), mobile_login=(user, password) if password else None,
                        interactive_login_only=True)
        self.owner = (str(root), key)
        self.server = NjfuMcpServer(paths=paths)
        self.authorized = bool(user and (password or paths.cas_jar.is_file()))
        self.rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                "clientInfo": {"name": "南林通", "version": "1"}})
        self.server.handle_message({"jsonrpc": "2.0", "method": "notifications/initialized"})
        tools = self.rpc("tools/list", {})["tools"]
        # Native task forms are separate from chat and never accept model-supplied arguments.
        # Read actual routing rows instead of accepting mentions in unrelated prose.
        routes = [line for line in skill.splitlines() if line.startswith("|") and "njfu_" in line]
        routed = set(re.findall(r"njfu_[a-z_]+", "\n".join(routes)))
        self.writes = {t["name"] for t in tools if not t["annotations"]["readOnlyHint"]
                       and t["name"] in campus_tasks.WRITES and t["name"] in routed and t["name"] in reference}
        self.refresh = "njfu_refresh_login" in routed and "njfu_refresh_login" in reference
        self.read = {t["name"] for t in tools if t["annotations"]["readOnlyHint"]
                     and t["name"] in routed and t["name"] in reference}
        self.count = len(tools)
        self.auth_tools = {t["name"] for t in tools if t["name"] in
                           ("njfu_login_begin","njfu_login_verify","njfu_refresh_login")
                           and t["name"] in routed and t["name"] in reference}

    def rpc(self, method, params):
        return self.server.handle_message({"jsonrpc": "2.0", "id": 1,
                                           "method": method, "params": params})["result"]

    def call(self, name, **args):
        refresh = name == "njfu_refresh_login" and self.refresh and args.get("force") is False
        if not refresh and name not in self.read and name not in ("njfu_login_begin", "njfu_login_verify"):
            raise Notice("该操作未开放。")
        if not self.authorized and name != "njfu_status":
            raise Reconnect("请先登录南林账号。")
        result = self.rpc("tools/call", {"name": name, "arguments": args})
        data = json.loads(result["content"][0]["text"])
        if result.get("isError"):
            kind = data.get("error", {}).get("kind")
            if kind in ("rate_limited","maintenance") and data["error"].get("source") == "jwxt":
                seconds = data["error"].get("retryAfterSeconds")
                if type(seconds) is int and 0 < seconds <= 10**12:
                    reason = "教务查询过于频繁" if kind == "rate_limited" else "教务暂不可用"
                    raise Notice(f"{reason}，请在 {seconds} 秒后重试。")
            if kind == "jwxt_entry":
                status = data["error"].get("httpStatus")
                if type(status) is int and 400 <= status <= 599:
                    raise Notice(ERRORS[kind] + f" HTTP {status}。")
            if kind in ("missing_credential", "auth_expired", "credential_invalid", "challenge_required") and name not in ("njfu_login_begin", "njfu_login_verify"):
                stage = {"njfu_jw_exams":" 诊断码 E1（身份验证）。","njfu_jw_selection":" 诊断码 S1（身份验证）。"}.get(name,"")
                raise Reconnect(ERRORS[kind] + stage)
            raise Notice(ERRORS.get(kind, "本次查询未成功，请稍后再试。"))
        return data

    def academic_date(self, date):
        cal = self.call("njfu_jw_calendar")
        week = next((w["week"] for w in cal["weeks"]
                     if w["startDate"] <= date.isoformat() <= w["endDate"]), None)
        if not week or not 1 <= week <= 30:
            raise Notice("所选日期不在当前教学周历内，请换一个日期。")
        term = cal.get("semester", "")
        return dict(week=week, **({"semester": term} if re.fullmatch(r"\d{4}-\d{4}-[123]", term) else {}))

    def rooms(self, date, campus, slot, keyword=""):
        if campus not in CAMPUSES or slot not in SLOTS:
            raise Notice("请选择校区和节次。")
        period = self.academic_date(date)
        data = self.call("njfu_jw_classrooms", **period, weekday=date.isoweekday(),
                         campus=campus, slot=slot, match=keyword.strip())
        rooms = list(dict.fromkeys(data["freeRooms"]))
        header = f"{campus} · {date} · 第{period['week']}周 · 第{SLOTS[slot]}节"
        if not data["count"]:
            raise Notice(header + "\n没有匹配的教室，请试试其他关键词。")
        if not rooms:
            return header + "\n所选时段没有查到空教室。"
        return header + f"\n{len(rooms)} 间未排课，开放情况以现场为准\n\n" + "　".join(rooms)

    def electricity(self, today, days):
        if days not in (7, 30, 90):
            raise Notice("请选择账单范围。")
        start = today - dt.timedelta(days=days - 1)
        lines = []
        seen = set()
        for page in range(1, 11):
            data = self.call("njfu_icard_bills", dateFrom=start.isoformat(), dateTo=today.isoformat(),
                             page=page, limit=100)
            for entry in data["items"]:
                labels = [entry.get(k) or "" for k in ("merchant", "summary", "category", "location", "remark")]
                label = next((x for x in labels if re.search("电费|购电|买电|电量充值|宿舍用电|公寓用电", x)), "")
                order = entry.get("orderId")
                if not label or (order and order in seen):
                    continue
                if order:
                    seen.add(order)
                direction = "收入" if entry["direction"] == "income" else "支出"
                lines.append(f"{entry['time']}  {direction} ¥{abs(entry['amount']):.2f}\n{label}")
            if page >= data["pages"]:
                break
        header = f"{start} 至 {today} · 一卡通电费相关流水"
        if data["pages"] > page:
            header += "\n仅检查了前 1000 笔，请缩短日期范围。"
        return header + "\n\n" + ("\n\n".join(lines) or "没有匹配的交易。其他渠道的缴费可能未计入一卡通。")

    def answer(self, request):
        action = request["action"]
        if action == "task":
            return campus_tasks.run_task(self, request)
        if action in ("login","verify"):
            campus_tasks.invalidate()
        if action == "status":
            self.call("njfu_status")
            return f"南林 MCP 已启动 · 共 {self.count} 个工具，{len(self.read)} 个查询工具，{len(self.writes)} 个办理工具，{len(self.auth_tools)} 个认证工具\n已加载 njfu-mcp Skill 和参数说明。办理需本人核对并确认，登录和验证码在账号页完成。"
        if action == "login":
            result = self.call("njfu_login_begin")
            if result.get("status") == "sms_sent":
                return "sms"
            if result.get("status") != "ok":
                raise Notice("学校未能完成登录，请稍后再试。")
            return "ok"
        if action == "verify":
            result = self.call("njfu_login_verify", code=request["code"], trustDevice=False)
            if result.get("status") != "ok":
                raise Notice("验证未成功，请检查验证码。")
            return "ok"
        today = dt.date.fromisoformat(request["today"])
        date = dt.date.fromisoformat(request.get("date", request["today"]))
        if action == "electricity":
            return self.electricity(today, request["days"])
        if action == "rooms":
            return self.rooms(date, request["campus"], request["slot"], request.get("keyword", ""))
        if action == "week":
            return f"{date} 是第 {self.academic_date(date)['week']} 教学周。"
        if action == "academic":
            kind = request["kind"]
            name, args = {
                "grades": ("njfu_jw_grades", {"kind": "course", "displayMode": "max"}),
                "level": ("njfu_jw_grades", {"kind": "level"}),
                "exams": ("njfu_jw_exams", {}),
                "selection": ("njfu_jw_selection", {}),
            }[kind]
            if kind in ("exams", "selection") and request.get("semester"):
                args["semester"] = request["semester"]
            response = self.call(name, **args)
            rows = response.get("items")
            stage = {"exams":" 诊断码 E4。","selection":" 诊断码 S3。"}.get(kind, "")
            if not isinstance(rows,list) or not all(isinstance(item,dict) for item in rows):
                raise Notice("教务没有返回可核实的记录列表。" + stage)
            allowed = re.compile("课程名称|科目|成绩|学分|绩点|学期|地点|时间|日期|考场|座位|教室|考试名称|考试项目|考试批次|等级|分数|课程性质|教师|星期|节次|选课状态|课程类别|考核方式|课程名|考试类型|总评|考试场地|考试场次|校区|课程编号|学时|教学班")
            items = [{k:str(v).strip() for k,v in item.items() if allowed.search(k) and type(v) in (int,float,str) and str(v).strip()} for item in rows]
            if not all(items):
                raise Notice("教务部分记录没有可识别的栏目，未覆盖原记录。" + stage)
            data = {"items":items, "date":str(today)}
            if kind == "grades":
                data.update(performance(rows))
            if kind == "exams":
                data["exams"] = upcoming(rows, today)
                if response.get("missingBatches"):
                    data["missingBatches"] = response["missingBatches"]
                    data["exams"] = "—"
                data["semester"] = response.get("semester", "")
                if not rows:
                    data["emptyReason"] = ("教务本次返回的学期暂无个人考试安排。" if response.get("scope") == "semester" else
                                           "教务未列出本学期考试批次，请留意学校后续发布。" if response.get("sessionCount") == 0
                                           else "本学期已查询的批次中，暂无个人考试安排。")
            if kind == "selection":
                data["semester"] = response.get("semester", "")
                if response.get("selectionLog") is True:
                    data["selectionLog"] = True
                if not rows:
                    data["emptyReason"] = ("选课记录页本学期未列出操作记录，不能据此判断是否已选。"
                        if data.get("selectionLog") else "教务本次返回的学期没有选课结果。可到官方页切换学期核对；预选不等于已选。")
            return json.dumps(data, ensure_ascii=False)
        if action == "overview":
            data = performance(self.call("njfu_jw_grades", kind="course", displayMode="max")["items"])
            exams = self.call("njfu_jw_exams")
            data["exams"] = "—" if exams.get("missingBatches") else upcoming(exams["items"], today)
            data["date"] = today.isoformat()
            return json.dumps(data, ensure_ascii=False)
        if action == "schedule":
            period = self.academic_date(date)
            week = period.pop("week")
            data = self.call("njfu_jw_schedule", **period, weeks=[week], format="json")
            rows = [f"{c['classPeriod']} 节  {c['courseName']}  {c['classroom']}"
                    for c in data["courses"] if c["weekday"] == date.isoweekday()]
            return f"教务课表 · {date} · 第{week}周\n" + ("\n".join(rows) or "没查到当天的理论课。")
        if action == "balance":
            return "一卡通余额  ¥%.2f" % self.call("njfu_ehall_card")["balance"]
        if action == "bus":
            times = self.call("njfu_bus_schedules", date=date.isoformat())["schedules"]
            return f"{date} 班车\n" + "\n".join(f"{k}  {'、'.join(v) or '暂无班次'}" for k, v in times.items())
        if action == "courts":
            courts = self.call("njfu_badminton_grid", date=date.isoformat(), onlyAvailable=True)["courts"]
            rows = [f"{c['name']}  " + "、".join(s["startTime"] for s in c["slots"]) for c in courts]
            return f"{date} 淮安羽毛球空场\n" + ("\n".join(rows) or "没有可约时段。")
        if action in ("exams", "selection"):
            report = json.loads(self.answer({**request, "action":"academic", "kind":action}))
            header = report.get("semester") or ""
            if report.get("missingBatches"):
                header += f" · 仅部分安排，另有 {report['missingBatches']} 个批次未能读取。"
            if report.get("selectionLog"):
                header += " · 选课操作记录，请核对状态，不代表已选成功。"
            rows = ["  ".join(f"{k} {v}" for k,v in row.items()) for row in report["items"]]
            return (header + "\n\n" + ("\n\n".join(rows) or report["emptyReason"])).strip()
        if action == "profile":
            fields = self.call("njfu_jw_profile")["profile"]
            rows = [f"{k}  {v}" for k, v in fields.items() if v and k in {
                "院系", "学院", "院系名称", "所在学院", "专业", "专业名称", "年级", "班级", "行政班级", "学制",
                "学籍状态", "在校状态", "入学日期", "学历层次", "培养层次", "校区", "学籍异动"}]
            if not rows:
                raise Notice("未识别到可展示的学籍栏目，请打开教务学籍卡片核对。")
        elif action == "plan":
            data = self.call("njfu_jw_plan", kind="execution")
            rows = [f"{t['semester']} · {t['count']} 门 · {t['credits']} 学分\n" +
                    "、".join(c["name"] for c in t["courses"] if c["name"]) for t in data["terms"]]
        elif action == "certificates":
            rows = [f"{x['appliedAt']}  {x['type']}  {x['sendStatus']}"
                    for x in self.call("njfu_jw_certificates", mode="history")["items"]]
        elif action == "lookup":
            match = re.fullmatch(r"(教师|老师|班级|课程)课表(.+)", request.get("keyword", ""))
            if not match or not match[2].strip():
                raise Notice("请输入「教师课表 姓名」「班级课表 班级名」或「课程课表 课程名」。")
            kind = {"班级":"class", "课程":"course"}.get(match[1], "teacher")
            data = self.call("njfu_jw_lookup_schedule", kind=kind, query=match[2].strip())
            rows = []
            for x in data["items"]:
                busy = [f"{b['weekday']} {SLOTS.get(b['slot'], b['slot'])}  {b['content']}" for b in x["busy"]]
                rows.append(x["name"] + "\n" + "\n".join(busy + [x.get("remark", "")]).strip())
            if data["count"] > len(rows):
                rows.append(f"共 {data['count']} 项，仅显示前 {len(rows)} 项，请缩小关键词范围。")
        elif action == "summary":
            data = self.call("njfu_icard_summary")
            date_range, stats = data["period"], data["statistics"]
            return (f"{date_range['dateFrom']} 至 {date_range['dateTo']}\n"
                    f"收入 ¥{stats['income']:.2f}  支出 ¥{stats['expenses']:.2f}")
        elif action == "bookDetail":
            query = request.get("keyword", "").strip()
            if not query:
                raise Notice("请输入书名，例如「馆藏详情 森林生态学」。")
            books = self.call("njfu_lib_search", query=query, limit=10)["items"]
            book = next((x for x in books if x["title"] == query), books[0] if books else None)
            if not book or not book.get("recordId"):
                raise Notice("未找到可查询详情的书目，请换一个书名。")
            data = self.call("njfu_lib_book_detail", recordId=int(book["recordId"]))
            rows = [f"匹配书目《{book['title']}》 {book['author']}"]
            rows.extend("  ".join(filter(None, [x["library"], x["location"], x["callNo"], x["shelfNo"], x["status"]]))
                        for x in data["holdings"])
            if not data["holdings"]:
                rows.append("未返回馆藏位置。")
        elif action == "leaveDetail":
            leaves = self.call("njfu_zhxg_leave_list", includeNotifications=False)["leaves"]
            if not leaves or not leaves[0].get("leaveId"):
                raise Notice("未找到可查看的请假记录。")
            entry = leaves[0]
            info = self.call("njfu_zhxg_leave_detail", leaveId=entry["leaveId"],
                             includeReportBack=False, includeNotifications=False)["leave"]
            return (f"请假列表首条 · {info['leaveType']}\n{info['startTime']} 至 {info['endTime']}\n"
                    f"{entry['auditStatus']}  {entry['reportBackStatus']}")
        elif action == "reader":
            data = self.call("njfu_lib_profile", includeRules=False, includeMessages=False)
            reader = data["reader"]
            return (f"读者证 · {reader['cardStatus']}\n有效期至 {reader['validUntil'] or '未提供'}\n"
                    f"在借 {data['currentLoanCount']} 本")
        elif action == "rides":
            data = self.call("njfu_bus_records", scope="all")
            rows = [f"{label}  {x['date']}  {x['departureTime']}  {x['direction']}  {x.get('flowStatus') or ''}"
                    for k, label in (("regularBookings","常规"), ("fridayFreeBookings","周五免费"))
                    for x in data[k] if x]
        elif action == "bookings":
            data = self.call("njfu_badminton_status")
            return (f"淮安羽毛球 · 预约记录 {data['bookingsTotal']} 条\n"
                    f"候补记录 {data['waitlistTotal']} 条 · 未读通知 {data['unreadNotificationCount']} 条")
        elif action == "leaveNews":
            rows = [f"{x['time']}  {x['source']}  {'已读' if x['read'] else '未读'}\n{x['content']}"
                    for x in self.call("njfu_zhxg_leave_notifications")["notifications"]]
        elif action == "grades":
            name = "njfu_jw_grades"
            args = {"kind": "level"} if request.get("level") else {"displayMode": "max"}
            data = self.call(name, **args)
            if action == "grades" and not request.get("level"):
                summary = performance(data["items"])
            rows = ["  ".join(f"{k} {v}" for k, v in x.items() if v and
                              re.search("课程|科目|成绩|学分|绩点|学期|地点|时间|考场|座位|教室|考试名称|考试项目", k))
                    for x in data["items"]]
        elif action == "bills":
            data = self.call("njfu_icard_bills", limit=15)
            rows = [f"{x['time']}  {x['merchant'] or x['summary']}  "
                    f"{'收入' if x['direction'] == 'income' else '支出'} ¥{abs(x['amount']):.2f}"
                    for x in data["items"]]
        elif action == "notices":
            data = self.call("njfu_ehall_notices", scope="school" if request.get("school") else "dept")
            rows = [f"{x['publishedAt']}  {x['title']}" for x in data["items"]]
        elif action == "leave":
            data = self.call("njfu_zhxg_leave_list", includeNotifications=False)
            rows = [f"{x['startTime']} 至 {x['endTime']}  {x['auditStatus']}  {x['reportBackStatus']}"
                    for x in data["leaves"]]
        elif action == "loans":
            rows = [f"《{x['title']}》  应还 {x['dueDate']}" for x in self.call("njfu_lib_loans")["items"]]
        elif action == "books":
            query = request.get("keyword", "").strip()
            if not query:
                raise Notice("请输入书名，例如「找书 森林生态学」。")
            data = self.call("njfu_lib_search", query=query, limit=10)
            rows = [f"《{x['title']}》 {x['author']}  {x['callNo']}  在架 {x.get('onShelfCount') if x.get('onShelfCount') is not None else '未知'}"
                    for x in data["items"]]
        else:
            raise Notice("暂不支持这项操作。")
        if rows and not any(rows):
            raise Notice("学校返回的栏目有变化，暂时无法显示。")
        text = "\n\n".join(rows) or "没有查到相关记录。"
        if action == "grades" and not request.get("level") and summary["gpa"] != "—":
            return f"加权绩点 {summary['gpa']} · 计入 {summary['credits']} 学分\n仅统计含绩点的成绩，供参考\n\n{text}"
        return text


def school_session(root, user):
    """After an explicit official login only, narrow its CAS cookie to the same account's
    isolated school WebView. Never import a browser-supplied token or extend its lifetime."""
    from email.utils import formatdate
    from njfu_mcp.auth import UiaAuthManager
    if not user:
        return ""
    auth = UiaAuthManager(get_paths(Path(root) / hashlib.sha256(user.encode()).hexdigest()))
    now = dt.datetime.now(dt.timezone.utc).timestamp()
    for cookie in auth.load_jar():
        if (cookie.name not in ("TGC", "CASTGC") or not cookie.secure
                or cookie.domain.lower() not in ("uia.njfu.edu.cn", ".uia.njfu.edu.cn", ".njfu.edu.cn")
                or cookie.path not in ("/", "/authserver", "/authserver/", "/authserver/login")
                or (cookie.expires is not None and cookie.expires <= now)
                or not re.fullmatch(r"[\x21\x23-\x2b\x2d-\x3a\x3c-\x5b\x5d-\x7e]{1,4096}", cookie.value or "")):
            continue
        scope = "/authserver" if cookie.path == "/" else cookie.path
        expiry = "" if cookie.expires is None else "; Expires=" + formatdate(cookie.expires, usegmt=True)
        return f"{cookie.name}={cookie.value}; Path={scope}; Secure; HttpOnly; SameSite=Strict{expiry}"
    return ""


def run(root, user, password, skill, reference, request):
    try:
        request = json.loads(request)
        result = Campus(root, user, password, skill, reference).answer(request)
        if request["action"] == "task" and result.startswith("{"):
            return result  # Structured form values stay in the secured native panel.
        # Mask long account numbers, ID numbers and phone numbers in free text.
        return re.sub(r"(?<!\d)\d{10,19}[Xx]?(?!\d)", "******", result)
    except Reconnect as exc:
        return "REAUTH:" + str(exc)
    except Notice as exc:
        return str(exc)
    except Exception:
        return "校园服务暂时不可用，请检查登录状态或稍后再试。"
