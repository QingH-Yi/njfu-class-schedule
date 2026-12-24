"""淮安校区羽毛球场馆预约适配器（haymq.njfu.edu.cn）。"""

from __future__ import annotations

import datetime
import http.cookiejar
import json
import re
from typing import Any, Optional
import urllib.parse
import urllib.request
import uuid

from ..auth import EHALL_SERVICE, UiaAuthManager
from ..errors import AuthExpiredError, InvalidArgumentError, SchemaChangedError
from ..http_client import HTTP_TIMEOUT, fetch_url
from .base import CampusAdapter

HAYMQ_ORIGIN = "https://haymq.njfu.edu.cn"
HAYMQ_DOMAIN = "haymq.njfu.edu.cn"
HAYMQ_API_BASE = "/api/v1"

_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_TIME_RE = re.compile(r"^\d{2}:\d{2}$")


def _validate_date(val: str) -> str:
    s = (val or "").strip()
    if not _DATE_RE.match(s):
        raise InvalidArgumentError("date 格式须为 YYYY-MM-DD（例如 2026-12-22）")
    try:
        datetime.date.fromisoformat(s)
    except ValueError as e:
        raise InvalidArgumentError(f"date 不是合法日期：{s}") from e
    return s


def normalize_slots(raw_slots: Any) -> list[dict[str, str]]:
    """支持 ["18:15-19:15"] 或 [{"startTime":"18:15","endTime":"19:15"}] 两种时段输入。"""
    if not isinstance(raw_slots, list) or not raw_slots:
        raise InvalidArgumentError("slots 须为非空时段数组，如 [\"18:15-19:15\"]")
    out: list[dict[str, str]] = []
    for item in raw_slots:
        if isinstance(item, str):
            parts = [p.strip() for p in item.split("-", 1)]
            if len(parts) != 2 or not (_TIME_RE.match(parts[0]) and _TIME_RE.match(parts[1])):
                raise InvalidArgumentError(f"时段格式不合法（应为 HH:MM-HH:MM）：{item}")
            st, et = parts
        elif isinstance(item, dict):
            st = str(item.get("startTime") or "").strip()
            et = str(item.get("endTime") or "").strip()
            if not (_TIME_RE.match(st) and _TIME_RE.match(et)):
                raise InvalidArgumentError(f"时段对象格式不合法：{item}")
        else:
            raise InvalidArgumentError("slots 元素须为 'HH:MM-HH:MM' 字符串或 {startTime, endTime} 对象")
        if et <= st:
            raise InvalidArgumentError(f"结束时间须晚于开始时间：{st}-{et}")
        out.append({"startTime": st, "endTime": et})
    return out


def parse_badminton_grid(data: Any, *, only_available: bool = False, student_only: bool = False) -> dict[str, Any]:
    if not isinstance(data, dict):
        raise SchemaChangedError("羽毛球场地网格接口返回异常", system="badminton")
    courts_out: list[dict[str, Any]] = []
    available_count = 0
    for c in data.get("courts") or []:
        if not isinstance(c, dict):
            continue
        if student_only and c.get("identityLimit") == "STAFF_ONLY":
            continue
        slots = []
        for s in c.get("slots") or []:
            if not isinstance(s, dict):
                continue
            status = str(s.get("status") or "")
            if status == "AVAILABLE":
                available_count += 1
            if only_available and status != "AVAILABLE":
                continue
            slot_rec: dict[str, Any] = {
                "startTime": s.get("startTime"),
                "endTime": s.get("endTime"),
                "status": status,
            }
            if s.get("bookingId") is not None:
                slot_rec["bookingId"] = s.get("bookingId")
                slot_rec["bookingNo"] = s.get("bookingNo")
                slot_rec["cancellable"] = s.get("cancellable")
                slot_rec["cancelDeadlineAt"] = s.get("cancelDeadlineAt")
            slots.append(slot_rec)
        if only_available and not slots:
            continue
        courts_out.append(
            {
                "courtId": c.get("courtId"),
                "code": c.get("code"),
                "name": c.get("name"),
                "status": c.get("status"),
                "identityLimit": c.get("identityLimit"),
                "closed": bool(c.get("closed")),
                "slots": slots,
            }
        )
    return {
        "date": data.get("date"),
        "waitlistEnabled": bool(data.get("waitlistEnabled")),
        "availableSlotCount": available_count,
        "courtCount": len(courts_out),
        "courts": courts_out,
    }


class BadmintonAdapter(CampusAdapter):
    """淮安校区羽毛球场馆预约系统（haymq.njfu.edu.cn）全流程适配器。"""

    system_id = "badminton"
    origin = HAYMQ_ORIGIN
    domain = HAYMQ_DOMAIN
    service_url = EHALL_SERVICE
    requires_intranet = False

    def __init__(self, auth: UiaAuthManager, *, origin: str = HAYMQ_ORIGIN, opener_factory=None) -> None:
        super().__init__(auth, origin=origin, service_url=EHALL_SERVICE, opener_factory=opener_factory)
        self._token: str = ""

    def _has_satoken(self, jar: http.cookiejar.CookieJar) -> bool:
        return bool(self._token) or any(
            c.domain.lstrip(".") == HAYMQ_DOMAIN and c.name == "satoken" and c.value for c in jar
        )

    def _ensure_login(self, jar: http.cookiejar.CookieJar) -> None:
        if self._has_satoken(jar):
            return
        op = self._opener_factory(jar, follow_redirects=False)
        u = f"{self.origin}{HAYMQ_API_BASE}/auth/cas/login"
        last = None
        for _ in range(10):
            r = fetch_url(op, u, timeout=HTTP_TIMEOUT, system="badminton", allow_redirect_codes=True, check_maintenance=False)
            last = r
            loc = r.headers.get("location") or ""
            if "token=" in loc:
                frag = loc.split("#", 1)[1] if "#" in loc else loc
                if "?" in frag:
                    qs = urllib.parse.parse_qs(frag.split("?", 1)[1])
                    tok = (qs.get("token") or [""])[0]
                    if tok:
                        self._token = tok
            if r.status in (301, 302, 303, 307, 308) and loc:
                u = urllib.parse.urljoin(u, loc)
            else:
                break
        if last and ("uia.njfu.edu.cn/authserver/login" in last.url or 'id="fm1"' in last.text):
            raise AuthExpiredError("羽毛球预约系统统一认证会话失效", system="badminton")
        if not self._has_satoken(jar):
            raise AuthExpiredError("羽毛球预约系统未签发登录态（satoken）", system="badminton")

    def _api(
        self,
        jar: http.cookiejar.CookieJar,
        path: str,
        *,
        method: str = "GET",
        params: Optional[dict[str, Any]] = None,
        body: Optional[dict[str, Any]] = None,
        extra_headers: Optional[dict[str, str]] = None,
        allow_error: bool = False,
    ) -> dict[str, Any]:
        self._ensure_login(jar)
        op = self._opener_factory(jar, follow_redirects=True)
        full = f"{self.origin}{HAYMQ_API_BASE}{path}"
        if params:
            clean_p = {k: v for k, v in params.items() if v not in (None, "")}
            if clean_p:
                full += "?" + urllib.parse.urlencode(clean_p)
        hdrs: dict[str, str] = {"Accept": "application/json", "Referer": f"{self.origin}/"}
        if self._token:
            hdrs["Authorization"] = f"Bearer {self._token}"
            hdrs["satoken"] = self._token
        if extra_headers:
            hdrs.update(extra_headers)
        raw_body: Optional[bytes] = None
        if method in ("POST", "PUT", "PATCH") and body is not None:
            hdrs["Content-Type"] = "application/json;charset=UTF-8"
            raw_body = json.dumps(body, ensure_ascii=False).encode("utf-8")

        res = fetch_url(
            op,
            urllib.request.Request(full, data=raw_body, headers=hdrs, method=method),
            timeout=HTTP_TIMEOUT,
            system="badminton",
            check_maintenance=False,
        )
        if res.status == 401:
            self._token = ""
            raise AuthExpiredError("羽毛球预约登录态失效（HTTP 401）", system="badminton")
        try:
            obj = json.loads(res.text)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(f"羽毛球预约接口 {path} 未返回合法 JSON", system="badminton", detail=res.text[:200]) from e

        code = obj.get("code")
        if code in (401, 40100, 11011, 11012):
            self._token = ""
            raise AuthExpiredError("羽毛球预约登录态已过期", system="badminton")
        if code != 0 and not allow_error:
            msg = str(obj.get("message") or f"code={code}")
            raise InvalidArgumentError(f"羽毛球预约系统提示：{msg}")
        return obj

    def get_status(self, *, page: int = 1, limit: int = 20) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            profile = self._api(jar, "/auth/profile").get("data") or {}
            rules = (self._api(jar, "/auth/booking-rules", allow_error=True).get("data") or {}).get("content", "")
            my_bookings = self._api(jar, "/bookings/my", params={"page": max(1, page), "size": max(1, min(50, limit))}).get("data") or {}
            my_waitlist = self._api(jar, "/waitlist/my", allow_error=True).get("data") or {}
            notifs = self._api(jar, "/notifications", params={"page": 1, "size": 20}, allow_error=True).get("data") or {}

            return self.envelope(
                user={
                    "userId": profile.get("userId"),
                    "studentNo": profile.get("studentNo"),
                    "name": profile.get("name"),
                    "dept": profile.get("dept"),
                    "identityType": profile.get("identityType"),
                    "status": profile.get("status"),
                },
                quota=profile.get("quota"),
                cancelQuota=profile.get("cancel"),
                ban=profile.get("ban"),
                rules=rules,
                bookingsTotal=int(my_bookings.get("total") or 0),
                bookings=my_bookings.get("records") or [],
                waitlistTotal=int(my_waitlist.get("total") or 0),
                waitlist=my_waitlist.get("records") or [],
                unreadNotificationCount=int(profile.get("unreadNotifications") or 0),
                notifications=notifs.get("records") or [],
            )

        return self.authenticated(action)

    def get_grid(
        self,
        *,
        date: str = "",
        court_id: Optional[int] = None,
        only_available: bool = False,
        student_only: bool = True,
    ) -> dict[str, Any]:
        target_date = _validate_date(date) if date else ""

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            dates_data = self._api(jar, "/grid/dates").get("data") or {}
            open_dates = dates_data.get("dates") or []
            chosen_date = target_date
            if not chosen_date:
                first_open = next((d.get("date") for d in open_dates if d.get("openForBooking") and not d.get("closed")), None)
                chosen_date = first_open or datetime.date.today().isoformat()

            params: dict[str, Any] = {"date": chosen_date}
            if court_id is not None:
                params["courtId"] = court_id
            grid_raw = self._api(jar, "/grid", params=params).get("data")
            parsed = parse_badminton_grid(grid_raw, only_available=only_available, student_only=student_only)
            return self.envelope(openDates=open_dates, **parsed)

        return self.authenticated(action)

    def booking_action(
        self,
        *,
        action: str,
        court_id: Optional[int] = None,
        date: str = "",
        slots: Optional[list[Any]] = None,
        booking_id: Optional[int] = None,
        waitlist_id: Optional[int] = None,
        dry_run: bool = True,
    ) -> dict[str, Any]:
        valid = ("book", "cancel", "join_waitlist", "cancel_waitlist", "confirm_waitlist", "read_notifications")
        if action not in valid:
            raise InvalidArgumentError("action 仅支持 " + " / ".join(valid))

        def run(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if action == "read_notifications":
                if dry_run:
                    return self.envelope(dryRun=True, executed=False, preview={"action": action}, hint="传 dryRun=false 将通知全部标记已读。")
                self._api(jar, "/notifications/read-all", method="POST", body={})
                return self.envelope(dryRun=False, executed=True, action=action, message="已将全部预约通知标为已读")

            if action == "book":
                if court_id is None or court_id <= 0:
                    raise InvalidArgumentError("action=book 时必须提供有效的 courtId")
                d_str = _validate_date(date)
                norm_slots = normalize_slots(slots)

                profile = self._api(jar, "/auth/profile").get("data") or {}
                ban = profile.get("ban") or {}
                if ban.get("status") not in (None, "", "NONE"):
                    raise InvalidArgumentError(f"当前账号处于禁约状态（{ban.get('status')}），暂不可预约")

                grid = self._api(jar, "/grid", params={"date": d_str, "courtId": court_id}).get("data") or {}
                court = next((c for c in (grid.get("courts") or []) if c.get("courtId") == court_id), None)
                if not court:
                    raise InvalidArgumentError(f"未找到场地 courtId={court_id}")
                if court.get("closed") or court.get("status") != "OPEN":
                    raise InvalidArgumentError(f"场地 {court.get('code')} 当前未开放")
                if profile.get("identityType") == "STUDENT" and court.get("identityLimit") == "STAFF_ONLY":
                    raise InvalidArgumentError(f"场地 {court.get('code')} 为教工专属，学生不可预约")

                slot_index = {(s.get("startTime"), s.get("endTime")): s for s in (court.get("slots") or [])}
                for sl in norm_slots:
                    matched = slot_index.get((sl["startTime"], sl["endTime"]))
                    if not matched:
                        raise InvalidArgumentError(f"场地 {court.get('code')} 在 {d_str} 不存在时段 {sl['startTime']}-{sl['endTime']}")
                    if matched.get("status") != "AVAILABLE":
                        raise InvalidArgumentError(
                            f"场地 {court.get('code')} {d_str} {sl['startTime']}-{sl['endTime']} 当前不可约（状态：{matched.get('status')}）"
                        )

                preview = {
                    "action": "book",
                    "courtId": court_id,
                    "courtCode": court.get("code"),
                    "courtName": court.get("name"),
                    "bookDate": d_str,
                    "slots": norm_slots,
                    "currentQuota": profile.get("quota"),
                }
                if dry_run:
                    return self.envelope(
                        dryRun=True,
                        executed=False,
                        preview=preview,
                        hint="已核对场地与配额信息（尚未预约）。待用户确认后传 dryRun=false 提交预约。",
                    )

                res = self._api(
                    jar,
                    "/bookings",
                    method="POST",
                    body={"courtId": court_id, "bookDate": d_str, "slots": norm_slots},
                    extra_headers={"Idempotency-Key": str(uuid.uuid4())},
                )
                notifs = (self._api(jar, "/notifications", params={"page": 1, "size": 5}, allow_error=True).get("data") or {}).get("records") or []
                return self.envelope(
                    dryRun=False,
                    executed=True,
                    action="book",
                    booking=res.get("data"),
                    notifications=notifs,
                )

            if action == "cancel":
                if booking_id is None or booking_id <= 0:
                    raise InvalidArgumentError("action=cancel 时必须提供 bookingId")
                my_b = (self._api(jar, "/bookings/my", params={"page": 1, "size": 50}).get("data") or {}).get("records") or []
                target = next((b for b in my_b if b.get("id") == booking_id or b.get("bookingId") == booking_id), None)
                preview = {"action": "cancel", "bookingId": booking_id, "booking": target}
                if dry_run:
                    return self.envelope(
                        dryRun=True,
                        executed=False,
                        preview=preview,
                        hint="已核对取消预约信息（开始前 1 小时内不可取消）。待用户确认后传 dryRun=false 执行。",
                    )
                res = self._api(jar, f"/bookings/{booking_id}/cancel", method="POST", body={})
                notifs = (self._api(jar, "/notifications", params={"page": 1, "size": 5}, allow_error=True).get("data") or {}).get("records") or []
                return self.envelope(
                    dryRun=False,
                    executed=True,
                    action="cancel",
                    bookingId=booking_id,
                    result=res.get("data"),
                    notifications=notifs,
                )

            if action == "join_waitlist":
                if court_id is None or court_id <= 0:
                    raise InvalidArgumentError("action=join_waitlist 时必须提供 courtId")
                d_str = _validate_date(date)
                norm_slots = normalize_slots(slots)
                if len(norm_slots) != 1:
                    raise InvalidArgumentError("加入候补每次仅支持单个时段")
                sl = norm_slots[0]
                preview = {
                    "action": "join_waitlist",
                    "courtId": court_id,
                    "bookDate": d_str,
                    "startTime": sl["startTime"],
                    "endTime": sl["endTime"],
                }
                if dry_run:
                    return self.envelope(dryRun=True, executed=False, preview=preview, hint="已核对候补信息（尚未提交）。待用户确认后传 dryRun=false 加入候补。")
                res = self._api(
                    jar,
                    "/waitlist",
                    method="POST",
                    body={"courtId": court_id, "bookDate": d_str, "startTime": sl["startTime"], "endTime": sl["endTime"]},
                )
                return self.envelope(dryRun=False, executed=True, action=action, waitlist=res.get("data"))

            # cancel_waitlist / confirm_waitlist
            if waitlist_id is None or waitlist_id <= 0:
                raise InvalidArgumentError(f"action={action} 时必须提供 waitlistId")
            preview = {"action": action, "waitlistId": waitlist_id}
            if dry_run:
                return self.envelope(dryRun=True, executed=False, preview=preview, hint="已核对候补操作信息（尚未执行）。待用户确认后传 dryRun=false 执行。")
            if action == "cancel_waitlist":
                res = self._api(jar, "/waitlist", method="DELETE", params={"id": waitlist_id})
            else:
                res = self._api(jar, f"/waitlist/{waitlist_id}/confirm", method="POST", body={})
            return self.envelope(dryRun=False, executed=True, action=action, waitlistId=waitlist_id, result=res.get("data"))

        return self.authenticated(run)
