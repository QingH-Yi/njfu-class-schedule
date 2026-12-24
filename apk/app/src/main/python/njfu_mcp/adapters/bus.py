"""白马校区班车预约适配器（apaas.njfu.edu.cn/app/139）。"""

from __future__ import annotations

import base64
import datetime
import html as htmllib
import http.cookiejar
import json
import re
import time
from typing import Any, Optional
import urllib.parse
import urllib.request

from ..auth import EHALL_SERVICE, UiaAuthManager
from ..errors import AuthExpiredError, InvalidArgumentError, SchemaChangedError
from ..http_client import HTTP_TIMEOUT, fetch_url
from .base import CampusAdapter

APAAS_ORIGIN = "https://apaas.njfu.edu.cn"
APAAS_DOMAIN = "apaas.njfu.edu.cn"
BUS_APP_ID = "139"

FORM_REGULAR = {
    "mode": "regular",
    "formId": "1740",
    "formCode": "c79a30c4687446a1921a941cbcd53759",
    "title": "白马校区班车-学生乘坐预约",
    "hasFlow": False,
}
FORM_FRIDAY_FREE = {
    "mode": "friday_free",
    "formId": "2130",
    "formCode": "b6b55cc80af94795a6d24cfc3158e2cc",
    "title": "学生免费乘坐预约（只限周五）",
    "hasFlow": True,
}

DIRECTIONS = ("新庄到白马", "白马到新庄")
_WEEKDAY_NAMES = ("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def weekday_zh(date_str: str) -> str:
    dt = datetime.date.fromisoformat(date_str)
    return _WEEKDAY_NAMES[dt.weekday()]


def _validate_date(val: str) -> str:
    s = (val or "").strip()
    if not _DATE_RE.match(s):
        raise InvalidArgumentError("date 格式须为 YYYY-MM-DD（例如 2026-12-22）")
    try:
        datetime.date.fromisoformat(s)
    except ValueError as e:
        raise InvalidArgumentError(f"date 不是合法日期：{s}") from e
    return s


def _decode_jwt_exp(token: str) -> float:
    parts = (token or "").split(".")
    if len(parts) != 3:
        return time.time() + 3600
    p = parts[1] + "=" * (-len(parts[1]) % 4)
    try:
        obj = json.loads(base64.urlsafe_b64decode(p.encode("ascii")).decode("utf-8", "replace"))
        if isinstance(obj, dict) and obj.get("exp"):
            return float(obj["exp"])
    except Exception:
        pass
    return time.time() + 3600


def _mask_phone(val: Any) -> str:
    s = re.sub(r"\s+", "", str(val or ""))
    if re.fullmatch(r"1\d{10}", s):
        return s[:3] + "****" + s[-4:]
    return s


def _clean_html(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    return re.sub(r"\s+", " ", htmllib.unescape(txt)).strip()


def parse_bus_record_row(row: dict[str, Any], *, mode: str = "regular") -> dict[str, Any]:
    """将 aPaaS 表单记录中的字段 model 映射为人类可读的结构化班车预约对象。"""
    if not isinstance(row, dict):
        return {}
    member = row.get("singlemember_1722577935053")
    member_name = member.get("name", "") if isinstance(member, dict) else str(member or "")
    dept = row.get("singledepartment_1765178215466")
    dept_name = dept.get("name", "") if isinstance(dept, dict) else str(dept or "")
    rec: dict[str, Any] = {
        "recordId": row.get("id") or row.get("docId") or "",
        "mode": mode,
        "name": member_name or str(row.get("createUserName") or ""),
        "studentNo": str(row.get("input_1722577944279") or ""),
        "college": dept_name,
        "phone": _mask_phone(row.get("input_1765178311208")),
        "date": str(row.get("date_1722578006192") or ""),
        "weekday": str(row.get("input_1733709239987") or row.get("input_1722578025620") or ""),
        "direction": str(row.get("radio_1722578263236") or ""),
        "departureTime": str(row.get("select_1722578319690") or ""),
        "isFull": str(row.get("input_1765175411646") or ""),
        "createdAt": str(row.get("createTime") or ""),
        "flowStatus": row.get("flowStatus") or row.get("status"),
        "instanceId": row.get("instanceId") or row.get("processInstanceId") or "",
    }
    if mode == "friday_free":
        rec["seatNo"] = str(row.get("select_1790148076785") or "")
        rec["reason"] = str(row.get("input_1725242108921") or "")
    else:
        rec["feedback"] = str(row.get("input_1725242108921") or "")
    return rec


def parse_workflow_rows(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"total": 0, "count": 0, "items": []}
    d = payload["data"]
    rows = d.get("rows") if isinstance(d.get("rows"), list) else []
    items: list[dict[str, Any]] = []
    for r in rows:
        if not isinstance(r, dict):
            continue
        items.append(
            {
                "instanceId": r.get("instanceId") or r.get("processInstanceId") or r.get("id"),
                "taskId": r.get("taskId") or "",
                "formTitle": str(r.get("formTitle") or r.get("title") or "").strip(),
                "formCode": str(r.get("formCode") or "").strip(),
                "nodeName": str(r.get("nodeName") or r.get("currentNodeName") or "").strip(),
                "status": r.get("status") or r.get("flowStatus"),
                "creator": str(r.get("createUserName") or r.get("starterName") or "").strip(),
                "createdAt": str(r.get("createTime") or "").strip(),
                "summary": r.get("summary") or r.get("dataLabel") or "",
            }
        )
    return {
        "total": int(d.get("totalRows") or len(items)),
        "count": len(items),
        "items": items,
    }


def _extract_widget_by_model(form_data: dict[str, Any], model: str) -> Optional[dict[str, Any]]:
    fj = form_data.get("formJson") or {}
    if isinstance(fj, str):
        try:
            fj = json.loads(fj)
        except json.JSONDecodeError:
            return None
    for w in fj.get("list") or []:
        if isinstance(w, dict) and w.get("model") == model:
            return w
    return None


def _extract_form_notice(form_data: dict[str, Any]) -> str:
    fj = form_data.get("formJson") or {}
    if isinstance(fj, str):
        try:
            fj = json.loads(fj)
        except json.JSONDecodeError:
            return ""
    for w in fj.get("list") or []:
        if isinstance(w, dict) and w.get("type") == "divider":
            tt = (w.get("options") or {}).get("titleText")
            if tt and not (w.get("options") or {}).get("hidden"):
                return _clean_html(str(tt))
    return ""


class BusAdapter(CampusAdapter):
    """南京林业大学白马班车预约系统（apaas.njfu.edu.cn/app/139）适配器。"""

    system_id = "bus"
    origin = APAAS_ORIGIN
    domain = APAAS_DOMAIN
    service_url = EHALL_SERVICE
    requires_intranet = False

    def __init__(self, auth: UiaAuthManager, *, origin: str = APAAS_ORIGIN, opener_factory=None) -> None:
        super().__init__(auth, origin=origin, service_url=EHALL_SERVICE, opener_factory=opener_factory)
        self._token: str = ""
        self._token_exp: float = 0.0

    def _clear_token(self) -> None:
        self._token = ""
        self._token_exp = 0.0

    def _ensure_token(self, jar: http.cookiejar.CookieJar) -> None:
        if self._token and (self._token_exp - 120.0) > time.time():
            return
        op = self._opener_factory(jar, follow_redirects=False)
        redir_path = f"/app/{BUS_APP_ID}/flow/todo"
        third_redirect = f"{self.origin}/oauth/succ?redirect={urllib.parse.quote(redir_path, safe='')}"

        req1 = urllib.request.Request(
            f"{self.origin}/api/authorize/getAuthorizeUrl",
            data=json.dumps({"thirdAuthRedirect": third_redirect}).encode("utf-8"),
            headers={"Content-Type": "application/json;charset=UTF-8", "Accept": "application/json"},
            method="POST",
        )
        r1 = fetch_url(op, req1, timeout=HTTP_TIMEOUT, system="bus", check_maintenance=False)
        d1 = json.loads(r1.text)
        auth_url = (d1.get("data") or {}).get("url")
        if not auth_url:
            raise SchemaChangedError("aPaaS 未返回 CAS 授权跳转地址", system="bus", detail=r1.text[:200])

        u = auth_url
        callback_url = ""
        last = None
        for _ in range(10):
            r = fetch_url(op, u, timeout=HTTP_TIMEOUT, system="bus", allow_redirect_codes=True, check_maintenance=False)
            last = r
            loc = r.headers.get("location") or ""
            if r.status in (301, 302, 303, 307, 308) and loc:
                u = urllib.parse.urljoin(u, loc)
                if "/oauth/succ" in u:
                    callback_url = u
                    break
            else:
                break

        if not callback_url:
            if last and ("uia.njfu.edu.cn/authserver/login" in last.url or 'id="fm1"' in last.text):
                raise AuthExpiredError("白马班车预约统一认证会话失效", system="bus")
            raise AuthExpiredError("白马班车 CAS 单点登录未返回回调票据", system="bus")

        qs = urllib.parse.parse_qs(urllib.parse.urlparse(callback_url).query)
        authmode = (qs.get("authmode") or ["cas"])[0]
        ticket = (qs.get("ticket") or [""])[0]
        redir = (qs.get("redirect") or [redir_path])[0]
        if not ticket:
            raise AuthExpiredError("白马班车 CAS 回调缺少 ticket", system="bus")

        backurl = f"{self.origin}/oauth/succ?redirect={urllib.parse.quote(redir, safe='')}&authmode={authmode}"
        req2 = urllib.request.Request(
            f"{self.origin}/api/authorize",
            data=json.dumps({"redirect": redir, "authmode": authmode, "ticket": ticket, "backurl": backurl}).encode("utf-8"),
            headers={"Content-Type": "application/json;charset=UTF-8", "Accept": "application/json"},
            method="POST",
        )
        r2 = fetch_url(op, req2, timeout=HTTP_TIMEOUT, system="bus", check_maintenance=False)
        d2 = json.loads(r2.text)
        tok = (d2.get("data") or {}).get("token") if isinstance(d2.get("data"), dict) else ""
        if not tok:
            raise AuthExpiredError("白马班车系统未签发 Bearer 令牌", system="bus", detail=r2.text[:200])
        self._token = tok
        self._token_exp = _decode_jwt_exp(tok)

    def _api(
        self,
        jar: http.cookiejar.CookieJar,
        path: str,
        *,
        method: str = "POST",
        payload: Optional[dict[str, Any]] = None,
        allow_fail: bool = False,
    ) -> dict[str, Any]:
        self._ensure_token(jar)
        op = self._opener_factory(jar, follow_redirects=True)
        full = f"{self.origin}/api{path}"
        hdrs = {
            "Authorization": f"Bearer {self._token}",
            "Accept": "application/json",
            "Referer": f"{self.origin}/app/{BUS_APP_ID}/flow/todo",
        }
        body: Optional[bytes] = None
        if method == "GET" and payload:
            full += "?" + urllib.parse.urlencode(payload)
        elif method in ("POST", "PUT", "PATCH", "DELETE"):
            hdrs["Content-Type"] = "application/json;charset=UTF-8"
            body = json.dumps(payload or {}, ensure_ascii=False).encode("utf-8")

        res = fetch_url(
            op,
            urllib.request.Request(full, data=body, headers=hdrs, method=method),
            timeout=HTTP_TIMEOUT,
            system="bus",
            check_maintenance=False,
        )
        if res.status == 401:
            self._clear_token()
            raise AuthExpiredError("白马班车令牌已过期（HTTP 401）", system="bus")
        try:
            obj = json.loads(res.text)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(f"白马班车接口 {path} 未返回合法 JSON", system="bus", detail=res.text[:200]) from e

        if obj.get("code") in (401, 403) and "token" in str(obj.get("message") or "").lower():
            self._clear_token()
            raise AuthExpiredError("白马班车会话已失效", system="bus")
        if not obj.get("success") and not allow_fail:
            msg = str(obj.get("message") or f"code={obj.get('code')}")
            raise InvalidArgumentError(f"白马班车预约系统提示：{msg}")
        return obj

    def _query_link_distinct(
        self,
        jar: http.cookiejar.CookieJar,
        form_meta: dict[str, Any],
        widget: dict[str, Any],
        *,
        cond: Optional[list[dict[str, Any]]] = None,
        size: int = 60,
    ) -> list[str]:
        opts = widget.get("options") or {}
        if opts.get("dataRely") and isinstance(opts["dataRely"].get("data"), dict):
            dr = opts["dataRely"]
            d = dr["data"]
            sort_cfg = dr.get("sort") or {}
            sort_arr = [{sort_cfg["model"]: sort_cfg["order"]}] if sort_cfg.get("model") else []
            payload = {
                "linkAppId": str(d.get("relyAppId") or BUS_APP_ID),
                "linkFormId": str(d.get("relyFormId") or ""),
                "linkFormCode": str(d.get("relyFormCode") or ""),
                "linkFieldId": str(d.get("relyField") or ""),
                "appId": BUS_APP_ID,
                "formId": form_meta["formId"],
                "formCode": form_meta["formCode"],
                "fieldId": widget["model"],
                "size": size,
                "from": 0,
                "sort": sort_arr,
                "filter": {"rel": (dr.get("filter") or {}).get("ref") or "and", "cond": cond or []},
            }
        elif opts.get("linkTableFieldConfig"):
            lc = opts["linkTableFieldConfig"]
            sort_cfg = lc.get("sort") or {}
            sort_arr = [{sort_cfg["model"]: sort_cfg["order"]}] if sort_cfg.get("model") else []
            payload = {
                "linkAppId": str(lc.get("appId") or BUS_APP_ID),
                "linkFormId": str(lc.get("formId") or ""),
                "linkFormCode": str(lc.get("formCode") or ""),
                "linkFieldId": str(lc.get("linkField") or ""),
                "appId": BUS_APP_ID,
                "formId": form_meta["formId"],
                "formCode": form_meta["formCode"],
                "fieldId": widget["model"],
                "size": size,
                "from": 0,
                "sort": sort_arr,
                "filter": {"rel": (lc.get("filter") or {}).get("rel") or "and", "cond": cond or []},
            }
        else:
            return []

        res = self._api(jar, "/data/link/field/distinct", payload=payload, allow_fail=True)
        vals = (res.get("data") or {}).get("values") if isinstance(res.get("data"), dict) else []
        return [str(v) for v in (vals or []) if v not in (None, "")]

    def _fetch_schedules_for_form(
        self,
        jar: http.cookiejar.CookieJar,
        form_meta: dict[str, Any],
        *,
        date_str: str,
        direction: str = "",
    ) -> dict[str, Any]:
        form_data = self._api(jar, f"/app/{BUS_APP_ID}/form/{form_meta['formCode']}", payload={}).get("data") or {}
        wk = weekday_zh(date_str)
        sel_w = _extract_widget_by_model(form_data, "select_1722578319690")

        dirs = [direction] if direction else list(DIRECTIONS)
        schedules: dict[str, list[str]] = {}
        if sel_w:
            dr_filter = ((sel_w.get("options") or {}).get("dataRely") or {}).get("filter") or {}
            cond_defs = dr_filter.get("cond") or []
            wk_rely_field = next(
                (c.get("relyField") for c in cond_defs if c.get("curField") in ("input_1733709239987", "input_1722578025620")),
                None,
            )
            dir_rely_field = next(
                (c.get("relyField") for c in cond_defs if c.get("curField") == "radio_1722578263236"),
                None,
            )
            for d_name in dirs:
                cond: list[dict[str, Any]] = []
                if wk_rely_field:
                    cond.append({"field": wk_rely_field, "type": "input", "method": "eq", "value": wk})
                if dir_rely_field:
                    cond.append({"field": dir_rely_field, "type": "input", "method": "eq", "value": d_name})
                times = self._query_link_distinct(jar, form_meta, sel_w, cond=cond)
                schedules[d_name] = times
        else:
            for d_name in dirs:
                schedules[d_name] = []

        out: dict[str, Any] = {
            "mode": form_meta["mode"],
            "formTitle": form_data.get("title") or form_meta["title"],
            "formId": form_meta["formId"],
            "hasApprovalFlow": bool(form_data.get("hasFlow")),
            "date": date_str,
            "weekday": wk,
            "schedules": schedules,
        }
        notice = _extract_form_notice(form_data)
        if notice:
            out["notice"] = notice

        if form_meta["mode"] == "friday_free":
            seat_w = _extract_widget_by_model(form_data, "select_1790148076785")
            if seat_w:
                seats = sorted(self._query_link_distinct(jar, form_meta, seat_w, size=80))
                out["seats"] = seats
                out["seatCount"] = len(seats)

        return out

    def get_schedules(
        self,
        *,
        mode: str = "regular",
        date: str = "",
        direction: str = "",
    ) -> dict[str, Any]:
        if mode not in ("regular", "friday_free"):
            raise InvalidArgumentError("mode 仅支持 regular（常规预约）/ friday_free（周五免费预约）")
        if direction and direction not in DIRECTIONS:
            raise InvalidArgumentError("direction 仅支持 新庄到白马 / 白马到新庄")
        d_str = _validate_date(date) if date else datetime.date.today().isoformat()
        form_meta = FORM_REGULAR if mode == "regular" else FORM_FRIDAY_FREE

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            info = self._fetch_schedules_for_form(jar, form_meta, date_str=d_str, direction=direction)
            return self.envelope(**info)

        return self.authenticated(action)

    def get_records(
        self,
        *,
        scope: str = "all",
        page: int = 1,
        limit: int = 20,
        instance_id: str = "",
    ) -> dict[str, Any]:
        valid = ("all", "regular", "friday_free", "todo", "start", "handle", "cc")
        if scope not in valid:
            raise InvalidArgumentError("scope 仅支持 " + " / ".join(valid))

        pg = max(1, page)
        ps = max(1, min(50, limit))
        offset = (pg - 1) * ps

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if instance_id:
                iid = instance_id.strip()
                logs_raw = self._api(jar, f"/workflow/instance/log/{urllib.parse.quote(iid)}", method="GET", allow_fail=True)
                return self.envelope(instanceId=iid, logs=logs_raw.get("data") or [])

            payload: dict[str, Any] = {"scope": scope, "page": pg, "limit": ps}

            if scope in ("all", "regular"):
                q1 = self._api(
                    jar,
                    "/data/query",
                    payload={
                        "appId": BUS_APP_ID,
                        "formId": FORM_REGULAR["formId"],
                        "formCode": FORM_REGULAR["formCode"],
                        "permissionGroupId": "0",
                        "query": json.dumps({"from": offset, "size": ps, "sort": [{"createTime": {"order": "desc"}}]}),
                    },
                    allow_fail=True,
                )
                d1 = q1.get("data") if isinstance(q1.get("data"), dict) else {}
                rows1 = [parse_bus_record_row(r, mode="regular") for r in (d1.get("datas") or [])]
                payload["regularTotal"] = int(d1.get("count") or len(rows1))
                payload["regularBookings"] = rows1

            if scope in ("all", "friday_free"):
                q2 = self._api(
                    jar,
                    "/data/query",
                    payload={
                        "appId": BUS_APP_ID,
                        "formId": FORM_FRIDAY_FREE["formId"],
                        "formCode": FORM_FRIDAY_FREE["formCode"],
                        "permissionGroupId": "0",
                        "query": json.dumps({"from": offset, "size": ps, "sort": [{"createTime": {"order": "desc"}}]}),
                    },
                    allow_fail=True,
                )
                d2 = q2.get("data") if isinstance(q2.get("data"), dict) else {}
                rows2 = [parse_bus_record_row(r, mode="friday_free") for r in (d2.get("datas") or [])]
                payload["fridayFreeTotal"] = int(d2.get("count") or len(rows2))
                payload["fridayFreeBookings"] = rows2

            if scope in ("all", "todo"):
                cnt_todo = self._api(jar, "/workflow/task/count_todo", payload={"appId": BUS_APP_ID}, allow_fail=True)
                todo_raw = self._api(
                    jar,
                    "/workflow/task/query_todo",
                    payload={"appId": BUS_APP_ID, "page": pg, "pageSize": ps},
                    allow_fail=True,
                )
                payload["todoCount"] = int(cnt_todo.get("data") or 0)
                payload["todoTasks"] = parse_workflow_rows(todo_raw)["items"]

            if scope in ("all", "start"):
                st_raw = self._api(
                    jar,
                    "/workflow/process/instance/query_start",
                    payload={"appId": BUS_APP_ID, "page": pg, "pageSize": ps},
                    allow_fail=True,
                )
                parsed_st = parse_workflow_rows(st_raw)
                payload["startedFlowTotal"] = parsed_st["total"]
                payload["startedFlows"] = parsed_st["items"]

            if scope in ("all", "handle"):
                hd_raw = self._api(
                    jar,
                    "/workflow/process/instance/query_handle",
                    payload={"appId": BUS_APP_ID, "page": pg, "pageSize": ps},
                    allow_fail=True,
                )
                parsed_hd = parse_workflow_rows(hd_raw)
                payload["handledFlowTotal"] = parsed_hd["total"]
                payload["handledFlows"] = parsed_hd["items"]

            if scope in ("all", "cc"):
                cnt_cc = self._api(jar, "/workflow/task/count_unread_cc", payload={"appId": BUS_APP_ID}, allow_fail=True)
                cc_raw = self._api(
                    jar,
                    "/workflow/task/query_cc",
                    payload={"appId": BUS_APP_ID, "page": pg, "pageSize": ps},
                    allow_fail=True,
                )
                parsed_cc = parse_workflow_rows(cc_raw)
                payload["unreadCcCount"] = int(cnt_cc.get("data") or 0)
                payload["ccTasks"] = parsed_cc["items"]

            return self.envelope(**payload)

        return self.authenticated(action)

    def bus_action(
        self,
        *,
        action: str,
        date: str = "",
        direction: str = "",
        departure_time: str = "",
        phone: str = "",
        seat_no: str = "",
        reason: str = "",
        feedback: str = "",
        record_id: str = "",
        mode: str = "regular",
        dry_run: bool = True,
    ) -> dict[str, Any]:
        valid = ("book_regular", "book_friday_free", "cancel")
        if action not in valid:
            raise InvalidArgumentError("action 仅支持 book_regular / book_friday_free / cancel")

        def run(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if action == "cancel":
                rid = (record_id or "").strip()
                if not rid:
                    raise InvalidArgumentError("action=cancel 时必须提供 recordId")
                form_meta = FORM_REGULAR if mode == "regular" else FORM_FRIDAY_FREE
                form_data = self._api(jar, f"/app/{BUS_APP_ID}/form/{form_meta['formCode']}", payload={}).get("data") or {}
                pg_manage = next(
                    (str(p["id"]) for p in (form_data.get("dataPermissions") or []) if isinstance(p, dict) and p.get("type") == 10 and p.get("id")),
                    "0",
                )
                preview = {
                    "action": "cancel",
                    "mode": form_meta["mode"],
                    "formTitle": form_meta["title"],
                    "recordId": rid,
                }
                if dry_run:
                    return self.envelope(
                        dryRun=True,
                        executed=False,
                        preview=preview,
                        hint="已核对取消预约信息（尚未执行）。待用户确认后传 dryRun=false 删除该预约记录。",
                    )
                res = self._api(
                    jar,
                    "/data/delete",
                    payload={
                        "appId": BUS_APP_ID,
                        "formId": form_meta["formId"],
                        "formCode": form_meta["formCode"],
                        "docIds": [rid],
                        "permissionGroupId": pg_manage,
                    },
                )
                return self.envelope(
                    dryRun=False,
                    executed=True,
                    action="cancel",
                    recordId=rid,
                    serverMessage=str(res.get("message") or "已取消预约"),
                )

            # book_regular / book_friday_free
            d_str = _validate_date(date)
            wk = weekday_zh(d_str)
            if action == "book_friday_free" and wk != "星期五":
                raise InvalidArgumentError(f"学生免费乘坐预约仅限周五，所选日期 {d_str} 为{wk}")
            if direction not in DIRECTIONS:
                raise InvalidArgumentError("direction 必须为 新庄到白马 或 白马到新庄")
            dep_time = (departure_time or "").strip()
            if not dep_time:
                raise InvalidArgumentError("departureTime（发车时间）不能为空，可先调用 njfu_bus_schedules 查看当日班次")

            form_meta = FORM_REGULAR if action == "book_regular" else FORM_FRIDAY_FREE
            if action == "book_friday_free":
                if not (seat_no or "").strip():
                    raise InvalidArgumentError("周五免费预约必须提供 seatNo（座位号，如 01）")
                if not (reason or "").strip():
                    raise InvalidArgumentError("周五免费预约必须填写 reason（申请理由）")

            # 读取表单元数据、用户信息与当日实时可约班次
            form_data = self._api(jar, f"/app/{BUS_APP_ID}/form/{form_meta['formCode']}", payload={}).get("data") or {}
            ui_raw = self._api(jar, "/profile/userinfo", payload={}).get("data") or {}
            u = ui_raw.get("userInfo") or {}
            departs = u.get("departs") or []
            first_dept = departs[0] if departs and isinstance(departs[0], dict) else {}

            sched = self._fetch_schedules_for_form(jar, form_meta, date_str=d_str, direction=direction)
            available_times = sched["schedules"].get(direction) or []
            if available_times and dep_time not in available_times:
                raise InvalidArgumentError(
                    f"{d_str}（{wk}）{direction} 无 {dep_time} 班次，可选发车时间：{' / '.join(available_times)}"
                )
            if action == "book_friday_free" and sched.get("seats") and seat_no.strip() not in sched["seats"]:
                raise InvalidArgumentError(f"座位号 {seat_no} 不在可选范围内（01-46）")

            # 自动从校园档案联动表查询默认手机号与学生类型（动态读取 dataRely 的 relyField）
            actual_phone = (phone or "").strip()
            if not actual_phone:
                phone_w = _extract_widget_by_model(form_data, "input_1765178311208")
                if phone_w and u.get("id"):
                    p_conds = (((phone_w.get("options") or {}).get("dataRely") or {}).get("filter") or {}).get("cond") or []
                    p_rely_f = p_conds[0].get("relyField") if p_conds else "singlemember_1704952124232"
                    p_vals = self._query_link_distinct(
                        jar,
                        form_meta,
                        phone_w,
                        cond=[{"field": p_rely_f, "type": "singlemember", "method": "eq", "value": str(u["id"])}],
                        size=5,
                    )
                    if p_vals:
                        actual_phone = p_vals[0]
            if not actual_phone:
                raise InvalidArgumentError("未能自动获取默认手机号，请显式传入 phone 参数")

            student_type = ""
            st_w = _extract_widget_by_model(form_data, "input_1765174415040")
            if st_w and u.get("id"):
                s_conds = (((st_w.get("options") or {}).get("dataRely") or {}).get("filter") or {}).get("cond") or []
                s_rely_f = s_conds[0].get("relyField") if s_conds else "singlemember_1704952124232"
                st_vals = self._query_link_distinct(
                    jar,
                    form_meta,
                    st_w,
                    cond=[{"field": s_rely_f, "type": "singlemember", "method": "eq", "value": str(u["id"])}],
                    size=5,
                )
                if st_vals:
                    student_type = st_vals[0]

            pg_submit = next(
                (str(p["id"]) for p in (form_data.get("dataPermissions") or []) if isinstance(p, dict) and p.get("type") == 1 and p.get("id")),
                "0",
            )
            now_dt = datetime.datetime.now()
            form_payload_data: dict[str, Any] = {
                "singlemember_1722577935053": {"id": str(u.get("id") or ""), "name": str(u.get("name") or "")},
                "input_1722577944279": str(u.get("account") or ""),
                "input_1765174415040": student_type,
                "singledepartment_1765178215466": {"id": str(first_dept.get("id") or ""), "name": str(first_dept.get("name") or "")},
                "input_1765178258581": str(first_dept.get("id") or ""),
                "input_1765178311208": actual_phone,
                "date_1722578006192": d_str,
                "input_1727834905841": d_str.replace("-", ""),
                "input_1722578025620": wk,
                "input_1733709239987": wk,
                "radio_1722578263236": direction,
                "select_1722578319690": dep_time,
                "date_1722843853398": now_dt.strftime("%Y-%m-%d"),
                "date_1722843734815": now_dt.strftime("%Y-%m-%d %H:%M"),
            }
            if action == "book_friday_free":
                form_payload_data["select_1790148076785"] = seat_no.strip()
                form_payload_data["input_1725242108921"] = reason.strip()
            else:
                form_payload_data["input_1725242108921"] = (feedback or "").strip()

            preview = {
                "action": action,
                "formTitle": form_meta["title"],
                "studentNo": u.get("account"),
                "name": u.get("name"),
                "college": first_dept.get("name"),
                "phone": _mask_phone(actual_phone),
                "date": d_str,
                "weekday": wk,
                "direction": direction,
                "departureTime": dep_time,
                "availableTimesForDay": available_times,
                "hasApprovalFlow": form_meta["hasFlow"],
            }
            if action == "book_friday_free":
                preview["seatNo"] = seat_no.strip()
                preview["reason"] = reason.strip()

            if dry_run:
                return self.envelope(
                    dryRun=True,
                    executed=False,
                    preview=preview,
                    hint="已核对班次与预约信息（尚未提交）。待用户确认后传 dryRun=false 提交预约。",
                )

            create_body: dict[str, Any] = {
                "appId": BUS_APP_ID,
                "formId": form_meta["formId"],
                "formCode": form_meta["formCode"],
                "permissionGroupId": pg_submit,
                "needFlow": form_meta["hasFlow"],
                "data": form_payload_data,
            }
            if form_meta["hasFlow"]:
                create_body["flowAction"] = "submit"

            res = self._api(jar, "/data/create", payload=create_body)
            return self.envelope(
                dryRun=False,
                executed=True,
                action=action,
                serverMessage=str(res.get("message") or "班车预约提交成功"),
                result=res.get("data"),
            )

        return self.authenticated(run)
