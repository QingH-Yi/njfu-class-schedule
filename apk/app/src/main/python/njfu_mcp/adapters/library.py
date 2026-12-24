"""图书借阅系统适配器（findnjfu.libsp.cn）：读者账户、借阅续借、预约与馆藏检索。"""

from __future__ import annotations

import base64
import datetime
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

LIB_ORIGIN = "https://findnjfu.libsp.cn"
LIB_DOMAIN = "findnjfu.libsp.cn"
LIB_SSO_INIT = (
    "https://unified-auth.chaoxing.com/login_auth/v2/njfu/init"
    "?refer=https%3A%2F%2Ffindnjfu.libsp.cn%2Ffind%2Fsso%2Flogin%2Fnjfu%2F0%3FpageType%3D0"
)
DEFAULT_GROUP_CODE = "201427"
DEFAULT_MAPPING_PATH = "njfu"
DEFAULT_JWT_HEADER = "jwtOpacAuth"

_CARD_STATUS_MAP = {
    "1": "正常",
    "2": "挂失",
    "3": "暂停/冻结",
    "4": "注销",
    "5": "过期",
}

_REQUEST_STATUS_MAP = {
    "0": "等待处理",
    "1": "已到书待取",
    "2": "已完成",
    "3": "已取消",
    "4": "已过期",
}

_SEARCH_FIELD_MAP = {
    "keyword": "keyWord",
    "title": "title",
    "author": "author",
    "isbn": "isbn",
    "callNo": "callNo",
    "subject": "subject",
    "publisher": "publisher",
}


def decode_jwt_claims(token: str) -> dict[str, Any]:
    """仅解析 JWT 中间段声明（不输出原始 token，用于获取 exp / groupCode / sub）。"""
    parts = (token or "").split(".")
    if len(parts) != 3:
        return {}
    payload = parts[1]
    payload += "=" * (-len(payload) % 4)
    try:
        raw = base64.urlsafe_b64decode(payload.encode("ascii")).decode("utf-8", "replace")
        obj = json.loads(raw)
        return obj if isinstance(obj, dict) else {}
    except Exception:
        return {}


def _mask_phone(val: Any) -> str:
    s = re.sub(r"\s+", "", str(val or ""))
    if "*" in s:
        return s
    if re.fullmatch(r"1\d{10}", s):
        return s[:3] + "****" + s[-4:]
    if len(s) >= 7:
        return s[:3] + "****" + s[-2:]
    return s


def _mask_email(val: Any) -> str:
    s = str(val or "").strip()
    if "@" not in s:
        return ""
    if "*" in s:
        return s
    local, domain = s.split("@", 1)
    if len(local) <= 2:
        return "*" * len(local) + "@" + domain
    return local[0] + "***" + local[-1] + "@" + domain


def _days_until(date_str: str) -> Optional[int]:
    s = (date_str or "").strip()[:10]
    try:
        target = datetime.date.fromisoformat(s)
        return (target - datetime.date.today()).days
    except ValueError:
        return None


def parse_reader_profile(user_payload: Any) -> dict[str, Any]:
    """解析 /find/userInfo/getUserInfo，自动脱敏敏感字段。"""
    if not isinstance(user_payload, dict) or not isinstance(user_payload.get("data"), dict):
        raise SchemaChangedError("图书馆读者信息接口返回异常结构", system="library")
    u = user_payload["data"].get("user")
    if not isinstance(u, dict):
        raise SchemaChangedError("图书馆读者信息缺少 user 对象", system="library")
    status_code = str(u.get("cardStatus") or "").strip()
    return {
        "userId": u.get("userId"),
        "studentNo": str(u.get("primaryId") or u.get("userBarcode") or "").strip(),
        "name": str(u.get("name") or u.get("userName") or "").strip(),
        "college": str(u.get("collegeDept") or u.get("department") or "").strip(),
        "className": str(u.get("collegeClass") or "").strip(),
        "grade": str(u.get("collegeYear") or "").strip(),
        "libCode": str(u.get("libCode") or "").strip(),
        "cardStatus": _CARD_STATUS_MAP.get(status_code, status_code or "未知"),
        "cardStatusCode": status_code,
        "validUntil": str(u.get("endDate") or "").strip(),
        "prepayment": float(u.get("prepayment") or 0.0),
        "phone": _mask_phone(u.get("phone") or u.get("mobile") or ""),
        "email": _mask_email(u.get("email") or ""),
    }


def parse_loan_rules(payload: Any) -> list[dict[str, Any]]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), list):
        return []
    out: list[dict[str, Any]] = []
    for r in payload["data"]:
        if not isinstance(r, dict):
            continue
        out.append(
            {
                "ruleName": str(r.get("ruleName") or "").strip(),
                "ruleType": str(r.get("ruleType") or "").strip(),
                "maxBooks": str(r.get("maxBorrowingNumber") or "").strip(),
                "loanPeriod": str(r.get("normalLoanPeriod") or "").strip(),
                "maxRenewals": str(r.get("maxRenewalTime") or "").strip(),
                "locations": str(r.get("applicableLocation") or "").strip(),
            }
        )
    return out


def parse_loan_items(payload: Any, *, is_history: bool = False) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        raise SchemaChangedError("图书馆借阅列表接口返回异常结构", system="library")
    d = payload["data"]
    raw_list = d.get("searchResult") if isinstance(d.get("searchResult"), list) else []
    items: list[dict[str, Any]] = []
    for it in raw_list:
        if not isinstance(it, dict):
            continue
        due = str(it.get("normReturnDate") or it.get("dueDate") or "").strip()
        rec: dict[str, Any] = {
            "loanId": it.get("loanId"),
            "recordId": it.get("recordId"),
            "title": str(it.get("title") or "").strip(),
            "author": str(it.get("author") or "").strip(),
            "publisher": str(it.get("publisher") or "").strip(),
            "publishYear": str(it.get("publishYear") or "").strip(),
            "isbn": str(it.get("isbn") or "").strip(),
            "barcode": str(it.get("barcode") or it.get("propNo") or "").strip(),
            "callNo": str(it.get("callNo") or "").strip(),
            "location": str(it.get("curLocationName") or it.get("locationName") or "").strip(),
            "loanDate": str(it.get("loanDate") or "").strip(),
            "dueDate": due,
        }
        if is_history:
            rec["returnDate"] = str(it.get("returnDate") or "").strip()
        else:
            days_left = _days_until(due)
            rec["daysRemaining"] = days_left
            rec["overdue"] = (days_left is not None and days_left < 0)
            rec["renewCount"] = it.get("renewCount") if it.get("renewCount") is not None else it.get("reNewCount")
            rec["canRenew"] = it.get("canRenew")
        items.append(rec)

    res: dict[str, Any] = {
        "total": int(d.get("numFound") or len(items)),
        "count": len(items),
        "items": items,
    }
    if not is_history and d.get("loanNum") is not None:
        res["maxLoanQuota"] = int(d["loanNum"])
    return res


def parse_request_items(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"total": 0, "count": 0, "items": []}
    d = payload["data"]
    raw_list = d.get("list") if isinstance(d.get("list"), list) else []
    items: list[dict[str, Any]] = []
    for it in raw_list:
        if not isinstance(it, dict):
            continue
        code = str(it.get("requestStatus") or "").strip()
        items.append(
            {
                "requestId": it.get("requestId"),
                "recordId": it.get("recordId"),
                "itemId": it.get("itemId"),
                "title": str(it.get("title") or "").strip(),
                "author": str(it.get("author") or "").strip(),
                "isbn": str(it.get("isbn") or "").strip(),
                "barcode": str(it.get("barcode") or "").strip(),
                "callNo": str(it.get("callNo") or "").strip(),
                "pickupLocation": str(it.get("takeAddress") or it.get("takeLocationName") or "").strip(),
                "requestDate": str(it.get("requestDate") or "").strip(),
                "expireDate": str(it.get("reqestEndDate") or it.get("requestEndDate") or "").strip(),
                "status": _REQUEST_STATUS_MAP.get(code, code or "未知"),
                "statusCode": code,
            }
        )
    return {"total": int(d.get("total") or len(items)), "count": len(items), "items": items}


def parse_search_results(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        raise SchemaChangedError("馆藏检索接口返回异常结构", system="library")
    d = payload["data"]
    raw_list = d.get("searchResult") if isinstance(d.get("searchResult"), list) else []
    items: list[dict[str, Any]] = []
    for b in raw_list:
        if not isinstance(b, dict):
            continue
        items.append(
            {
                "recordId": b.get("recordId"),
                "title": str(b.get("title") or "").strip(),
                "author": str(b.get("author") or "").strip(),
                "publisher": str(b.get("publisher") or "").strip(),
                "publishYear": str(b.get("publishYear") or "").strip(),
                "isbn": str(b.get("isbn") or "").strip(),
                "callNo": str(b.get("callNoOne") or b.get("callNo") or "").strip(),
                "onShelfCount": b.get("onShelfCountI"),
                "totalCopies": b.get("physicalCount"),
            }
        )
    return {
        "total": int(d.get("numFound") or len(items)),
        "count": len(items),
        "items": items,
    }


def parse_hot_books(payload: Any) -> list[dict[str, Any]]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return []
    raw_list = payload["data"].get("result") if isinstance(payload["data"].get("result"), list) else []
    out: list[dict[str, Any]] = []
    for b in raw_list:
        if not isinstance(b, dict):
            continue
        out.append(
            {
                "recordId": b.get("recordId"),
                "title": str(b.get("title") or "").strip(),
                "author": str(b.get("author") or "").strip(),
                "publisher": str(b.get("publish") or b.get("publisher") or "").strip(),
                "publishYear": str(b.get("pubDate") or "").strip(),
                "isbn": str(b.get("isbn") or "").strip(),
                "callNo": str(b.get("callNo") or "").strip(),
                "loanCount": b.get("loanCount") or b.get("cnt"),
                "onShelfCount": b.get("canLoanCount"),
                "totalCopies": b.get("itemCount"),
            }
        )
    return out


def parse_new_books(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"total": 0, "count": 0, "items": []}
    d = payload["data"]
    raw_list = d.get("searchResult") if isinstance(d.get("searchResult"), list) else []
    items: list[dict[str, Any]] = []
    for b in raw_list:
        if not isinstance(b, dict):
            continue
        items.append(
            {
                "recordId": b.get("recordId"),
                "title": str(b.get("title") or "").strip(),
                "author": str(b.get("author") or "").strip(),
                "publisher": str(b.get("publisher") or "").strip(),
                "publishYear": str(b.get("publishYear") or "").strip(),
                "isbn": str(b.get("isbn") or "").strip(),
                "abstract": str(b.get("adstract") or b.get("abstract") or "").strip()[:240],
            }
        )
    return {"total": int(d.get("numFound") or len(items)), "count": len(items), "items": items}


def parse_physical_holdings(payload: Any) -> list[dict[str, Any]]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), list):
        return []
    out: list[dict[str, Any]] = []
    for it in payload["data"]:
        if not isinstance(it, dict):
            continue
        status = str(it.get("processType") or "").strip()
        rec: dict[str, Any] = {
            "itemId": it.get("itemId"),
            "barcode": str(it.get("barcode") or it.get("propNo") or "").strip(),
            "callNo": str(it.get("callNo") or "").strip(),
            "library": str(it.get("libName") or "").strip(),
            "location": str(it.get("curLocationName") or it.get("locationName") or "").strip(),
            "status": status,
            "onShelf": status in ("在架", "可借", "馆内阅览"),
            "shelfNo": str(it.get("shelfNo") or "").strip(),
            "inDate": str(it.get("inDate") or "").strip(),
        }
        due = str(it.get("dueDate") or it.get("normReturnDate") or "").strip()
        if due:
            rec["dueDate"] = due
        out.append(rec)
    return out


def parse_book_detail(payload: Any, record_id: int) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"recordId": record_id}
    d = payload["data"]
    bib = d.get("bean") if isinstance(d.get("bean"), dict) else d
    return {
        "recordId": record_id,
        "title": str(bib.get("title") or "").strip(),
        "author": str(bib.get("author") or "").strip(),
        "publisher": str(bib.get("publisher") or "").strip(),
        "publishYear": str(bib.get("publishYear") or "").strip(),
        "isbn": str(bib.get("isbn") or "").strip(),
        "callNo": str(bib.get("callNoOne") or bib.get("callNo") or "").strip(),
        "subjects": bib.get("subjects") or [],
        "abstract": str(bib.get("adstract") or bib.get("abstract") or "").strip()[:500],
        "pageInfo": str(bib.get("pageInfo") or bib.get("pagination") or "").strip(),
    }


def parse_library_messages(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"total": 0, "items": []}
    d = payload["data"]
    raw_list = d.get("list") if isinstance(d.get("list"), list) else []
    items: list[dict[str, Any]] = []
    for m in raw_list:
        if not isinstance(m, dict):
            continue
        items.append(
            {
                "id": m.get("id") or m.get("msgId"),
                "title": str(m.get("title") or m.get("msgTitle") or "").strip(),
                "content": str(m.get("content") or m.get("msgContent") or "").strip(),
                "time": str(m.get("createDate") or m.get("sendTime") or "").strip(),
                "read": str(m.get("readFlag") or "0") == "1",
            }
        )
    return {"total": int(d.get("total") or len(items)), "items": items}


class LibraryAdapter(CampusAdapter):
    """南京林业大学图书借阅系统（findnjfu.libsp.cn）适配器。"""

    system_id = "library"
    origin = LIB_ORIGIN
    domain = LIB_DOMAIN
    # 通过既有 CAS TGC（复用 ehall/通用统一认证）换票进入超星图书馆桥接页
    service_url = EHALL_SERVICE
    requires_intranet = False

    def __init__(
        self,
        auth: UiaAuthManager,
        *,
        origin: str = LIB_ORIGIN,
        opener_factory=None,
    ) -> None:
        super().__init__(auth, origin=origin, service_url=EHALL_SERVICE, opener_factory=opener_factory)
        self._jwt: str = ""
        self._jwt_header: str = DEFAULT_JWT_HEADER
        self._jwt_exp: float = 0.0
        self._group_code: str = DEFAULT_GROUP_CODE
        self._mapping_path: str = DEFAULT_MAPPING_PATH
        self._user_id: Optional[int] = None

    def _clear_jwt(self) -> None:
        self._jwt = ""
        self._jwt_exp = 0.0

    def _ensure_jwt(self, jar: http.cookiejar.CookieJar) -> None:
        if self._jwt and (self._jwt_exp - 120.0) > time.time():
            return

        op = self._opener_factory(jar, follow_redirects=False)
        url = LIB_SSO_INIT
        last_res = None
        for _ in range(12):
            res = fetch_url(op, url, timeout=HTTP_TIMEOUT, system="library", allow_redirect_codes=True)
            last_res = res
            loc = res.headers.get("location")
            if res.status in (301, 302, 303, 307, 308) and loc:
                url = urllib.parse.urljoin(url, loc)
                continue
            m_js = re.search(r"window\.location(?:\.href)?\s*=\s*['\"]([^'\"]+)['\"]", res.text)
            if m_js:
                url = urllib.parse.urljoin(url, m_js.group(1))
                continue
            break

        if last_res is None:
            raise SchemaChangedError("图书馆统一认证跳转失败", system="library")

        # 若停在 uia.njfu.edu.cn 登录页，说明 CAS TGC 已失效，交由 authenticated() 续期重试
        if "uia.njfu.edu.cn/authserver/login" in last_res.url or 'id="fm1"' in last_res.text:
            raise AuthExpiredError("图书馆统一认证会话失效，需刷新 CAS 票据", system="library")

        m_data = re.search(r'var\s+data\s*=\s*"([^"]+)"', last_res.text)
        m_time = re.search(r'var\s+time\s*=\s*"([^"]+)"', last_res.text)
        m_enc = re.search(r'var\s+enc\s*=\s*"([^"]+)"', last_res.text)
        m_ref = re.search(r'var\s+firstReferer\s*=\s*"([^"]+)"', last_res.text)
        if not (m_data and m_time and m_enc and m_ref):
            raise SchemaChangedError("超星图书馆单点登录桥接页结构变更", system="library", detail=last_res.text[:200])

        b_data, b_ts, b_enc, b_ref = m_data.group(1), m_time.group(1), m_enc.group(1), m_ref.group(1)
        q = urllib.parse.urlencode(
            {
                "data": b_data,
                "time": b_ts,
                "enc": b_enc,
                "displayName": "",
                "userRole": "3",
                "group1": "",
                "mobilePhone": "",
                "gender": "",
                "userid": "",
            }
        )
        fetch_url(
            op,
            f"https://unified-auth.chaoxing.com/login_auth/v2/cas/njfu/login?{q}",
            timeout=HTTP_TIMEOUT,
            system="library",
            check_maintenance=False,
        )

        sep = "&" if "?" in b_ref else "?"
        land_url = (
            f"{b_ref}{sep}data={urllib.parse.quote(b_data)}"
            f"&time={urllib.parse.quote(b_ts)}&enc={urllib.parse.quote(b_enc)}"
        )
        r_land = fetch_url(op, land_url, timeout=HTTP_TIMEOUT, system="library", allow_redirect_codes=True)
        loc = r_land.headers.get("location") or ""
        qs = urllib.parse.parse_qs(loc.split("?", 1)[1]) if "?" in loc else {}
        jwt = (qs.get("jwt") or [""])[0]
        if not jwt:
            raise AuthExpiredError("图书馆未签发访问令牌（JWT）", system="library", detail=loc[:200])

        claims = decode_jwt_claims(jwt)
        self._jwt = jwt
        self._jwt_header = (qs.get("jwtHeader") or [DEFAULT_JWT_HEADER])[0]
        self._jwt_exp = float(claims.get("exp") or (time.time() + 3600))
        self._group_code = str(claims.get("groupCode") or DEFAULT_GROUP_CODE)
        self._mapping_path = str(claims.get("mappingPath") or DEFAULT_MAPPING_PATH)
        if claims.get("sub") and str(claims["sub"]).isdigit():
            self._user_id = int(claims["sub"])

    def _lib_api(
        self,
        jar: http.cookiejar.CookieJar,
        path: str,
        *,
        method: str = "GET",
        payload: Optional[dict[str, Any]] = None,
        allow_fail: bool = False,
    ) -> dict[str, Any]:
        self._ensure_jwt(jar)
        op = self._opener_factory(jar, follow_redirects=True)
        headers = {
            "mappingPath": self._mapping_path,
            "groupCode": self._group_code,
            "x-lang": "CHI",
            "content-language": "zh_CN",
            "Accept": "application/json, text/plain, */*",
            "Referer": f"{self.origin}/",
            self._jwt_header: self._jwt,
        }
        full = self.origin.rstrip("/") + path
        body: Optional[bytes] = None
        if method == "GET" and payload:
            full += ("&" if "?" in full else "?") + urllib.parse.urlencode(payload)
        elif method == "POST":
            headers["Content-Type"] = "application/json;charset=UTF-8"
            body = json.dumps(payload or {}, ensure_ascii=False).encode("utf-8")

        req = urllib.request.Request(full, data=body, headers=headers, method=method)
        # 关闭 HTML 维护启发式（本接口纯 JSON，避免 JSON 内文案误触发）
        res = fetch_url(op, req, timeout=HTTP_TIMEOUT, system="library", check_maintenance=False)
        if res.status == 401:
            self._clear_jwt()
            raise AuthExpiredError("图书馆登录令牌已过期（HTTP 401）", system="library")

        raw = res.text.strip()
        try:
            obj = json.loads(raw)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(f"图书馆接口 {path} 未返回合法 JSON", system="library", detail=raw[:200]) from e

        if not isinstance(obj, dict):
            raise SchemaChangedError(f"图书馆接口 {path} 返回非对象结构", system="library")

        if obj.get("errCode") == 401 or obj.get("errorCode") == "401":
            self._clear_jwt()
            raise AuthExpiredError("图书馆登录信息过期，需重新签发令牌", system="library")

        if not obj.get("success") and not allow_fail:
            msg = str(obj.get("message") or obj.get("data") or "接口返回失败")
            raise SchemaChangedError(f"图书馆接口 {path} 失败：{msg}", system="library")

        return obj

    def get_profile(self, *, include_rules: bool = True, include_messages: bool = True) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            u_raw = self._lib_api(jar, "/find/userInfo/getUserInfo", method="GET")
            reader = parse_reader_profile(u_raw)
            uid = reader.get("userId") or self._user_id

            loans_raw = self._lib_api(jar, "/find/loanInfo/loanList", method="POST", payload={"page": 1, "rows": 5})
            loans_summary = parse_loan_items(loans_raw, is_history=False)

            fine_total = 0.0
            if uid is not None:
                m_raw = self._lib_api(
                    jar, "/find/account/getTotalMoney", method="GET", payload={"userId": uid}, allow_fail=True
                )
                if m_raw.get("success") and m_raw.get("data") is not None:
                    try:
                        fine_total = float(m_raw["data"])
                    except (TypeError, ValueError):
                        pass

            beh_raw = self._lib_api(
                jar,
                "/find/behaviourManager/getBehaviourList",
                method="POST",
                payload={"page": 1, "pageSize": 5},
                allow_fail=True,
            )
            violation_count = int((beh_raw.get("data") or {}).get("totalNum") or 0) if isinstance(beh_raw.get("data"), dict) else 0

            fav_raw = self._lib_api(jar, "/find/favorites/list", method="POST", payload={"page": 1, "rows": 20}, allow_fail=True)
            booklists = [
                {
                    "id": f.get("favoritesId"),
                    "name": str(f.get("favoritesName") or "").strip(),
                    "count": int(f.get("favCount") or 0),
                }
                for f in (fav_raw.get("data") or [])
                if isinstance(f, dict)
            ]

            payload: dict[str, Any] = {
                "reader": reader,
                "currentLoanCount": loans_summary["total"],
                "maxLoanQuota": loans_summary.get("maxLoanQuota"),
                "unpaidFine": fine_total,
                "currency": "CNY",
                "violationCount": violation_count,
                "booklists": booklists,
            }

            if include_rules:
                rules_raw = self._lib_api(jar, "/find/userInfo/UserLoanRules", method="POST", payload={}, allow_fail=True)
                payload["loanRules"] = parse_loan_rules(rules_raw)

            if include_messages:
                msg_raw = self._lib_api(
                    jar, "/find/lspNotice/getMsg", method="POST", payload={"page": 1, "rows": 10}, allow_fail=True
                )
                msgs = parse_library_messages(msg_raw)
                payload["messageCount"] = msgs["total"]
                payload["messages"] = msgs["items"]

            return self.envelope(**payload)

        return self.authenticated(action)

    def get_loans(self, *, kind: str = "current", page: int = 1, limit: int = 20) -> dict[str, Any]:
        if kind not in ("current", "history", "requests", "violations"):
            raise InvalidArgumentError("kind 仅支持 current / history / requests / violations")
        pg = max(1, page)
        ps = max(1, min(100, limit))

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if kind == "current":
                raw = self._lib_api(jar, "/find/loanInfo/loanList", method="POST", payload={"page": pg, "rows": ps})
                parsed = parse_loan_items(raw, is_history=False)
                msg_raw = self._lib_api(
                    jar, "/find/lspNotice/getMsg", method="POST", payload={"page": 1, "rows": 10}, allow_fail=True
                )
                msgs = parse_library_messages(msg_raw)
                return self.envelope(kind=kind, page=pg, limit=ps, notifications=msgs["items"], **parsed)

            if kind == "history":
                raw = self._lib_api(jar, "/find/loanInfo/loanHistoryList", method="POST", payload={"page": pg, "rows": ps})
                parsed = parse_loan_items(raw, is_history=True)
                return self.envelope(kind=kind, page=pg, limit=ps, **parsed)

            if kind == "requests":
                raw = self._lib_api(jar, "/find/subtenancy/requestManager", method="POST", payload={"page": pg, "rows": ps})
                parsed = parse_request_items(raw)
                return self.envelope(kind=kind, page=pg, limit=ps, **parsed)

            # violations
            raw = self._lib_api(
                jar, "/find/behaviourManager/getBehaviourList", method="POST", payload={"page": pg, "pageSize": ps}
            )
            d = raw.get("data") if isinstance(raw.get("data"), dict) else {}
            rows = d.get("result") if isinstance(d.get("result"), list) else []
            return self.envelope(
                kind=kind,
                page=pg,
                limit=ps,
                total=int(d.get("totalNum") or len(rows)),
                count=len(rows),
                items=rows,
            )

        return self.authenticated(action)

    def search_books(
        self,
        *,
        mode: str = "search",
        query: str = "",
        field: str = "keyword",
        only_on_shelf: bool = False,
        sort_by: str = "relevance",
        page: int = 1,
        limit: int = 10,
    ) -> dict[str, Any]:
        if mode not in ("search", "hot", "new"):
            raise InvalidArgumentError("mode 仅支持 search / hot / new")
        if mode == "search" and not (query or "").strip():
            raise InvalidArgumentError("mode=search 时 query 不能为空")
        if field not in _SEARCH_FIELD_MAP:
            raise InvalidArgumentError("field 仅支持 " + " / ".join(_SEARCH_FIELD_MAP))
        if sort_by not in ("relevance", "publishYear", "loanCount"):
            raise InvalidArgumentError("sortBy 仅支持 relevance / publishYear / loanCount")

        pg = max(1, page)
        ps = max(1, min(50, limit))

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if mode == "hot":
                raw = self._lib_api(jar, "/find/index/getHotLoan", method="POST", payload={"page": pg, "rows": ps})
                items = parse_hot_books(raw)
                return self.envelope(mode=mode, page=pg, limit=ps, count=len(items), items=items)

            if mode == "new":
                raw = self._lib_api(jar, "/find/index/getNewBook", method="POST", payload={"page": pg, "rows": ps})
                parsed = parse_new_books(raw)
                return self.envelope(mode=mode, page=pg, limit=ps, **parsed)

            sort_field = "relevance" if sort_by == "relevance" else ("pubDate" if sort_by == "publishYear" else "loanCount")
            sort_clause = "asc" if sort_by == "relevance" else "desc"
            body = {
                "docCode": [None],
                "searchFieldContent": query.strip(),
                "searchField": _SEARCH_FIELD_MAP[field],
                "matchMode": "2",
                "resourceType": [],
                "subject": [],
                "discode1": [],
                "publisher": [],
                "libCode": [],
                "locationId": [],
                "eCollectionIds": [],
                "neweCollectionIds": [],
                "curLocationId": [],
                "campusId": [],
                "kindNo": [],
                "collectionName": [],
                "author": [],
                "langCode": [],
                "countryCode": [],
                "publishBegin": None,
                "publishEnd": None,
                "coreInclude": [],
                "ddType": [],
                "verifyStatus": [],
                "group": [],
                "sortField": sort_field,
                "sortClause": sort_clause,
                "page": pg,
                "rows": ps,
                "onlyOnShelf": 1 if only_on_shelf else None,
                "searchItems": None,
                "keyWord": [],
                "newCoreInclude": [],
                "customSub": [],
                "customSub0": [],
                "indexSearch": 1,
            }
            raw = self._lib_api(jar, "/find/unify/search", method="POST", payload=body)
            parsed = parse_search_results(raw)
            return self.envelope(
                mode=mode,
                query=query.strip(),
                field=field,
                onlyOnShelf=only_on_shelf,
                page=pg,
                limit=ps,
                **parsed,
            )

        return self.authenticated(action)

    def get_book_detail(self, *, record_id: int, holdings_limit: int = 50) -> dict[str, Any]:
        if record_id <= 0:
            raise InvalidArgumentError("recordId 必须为正整数")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            det_raw = self._lib_api(
                jar, "/find/searchResultDetail/getDetail", method="GET", payload={"recordId": record_id}, allow_fail=True
            )
            book = parse_book_detail(det_raw, record_id)
            hold_raw = self._lib_api(
                jar,
                "/find/physical/groupitems",
                method="POST",
                payload={"recordId": record_id, "page": 1, "rows": max(1, min(100, holdings_limit))},
                allow_fail=True,
            )
            holdings = parse_physical_holdings(hold_raw)
            on_shelf = sum(1 for h in holdings if h.get("onShelf"))
            return self.envelope(
                book=book,
                totalCopies=len(holdings),
                onShelfCopies=on_shelf,
                holdings=holdings,
            )

        return self.authenticated(action)

    def library_action(
        self,
        *,
        action: str,
        loan_ids: Optional[list[int]] = None,
        request_id: Optional[int] = None,
        dry_run: bool = True,
    ) -> dict[str, Any]:
        if action not in ("renew", "cancel_request"):
            raise InvalidArgumentError("action 仅支持 renew / cancel_request")

        def run(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            if action == "renew":
                u_raw = self._lib_api(jar, "/find/userInfo/getUserInfo", method="GET")
                reader = parse_reader_profile(u_raw)
                if reader["cardStatusCode"] == "3":
                    raise InvalidArgumentError("读者证处于暂停/冻结状态，无法续借")

                loans_raw = self._lib_api(jar, "/find/loanInfo/loanList", method="POST", payload={"page": 1, "rows": 50})
                loans = parse_loan_items(loans_raw, is_history=False)["items"]
                if not loans:
                    raise InvalidArgumentError("当前没有在借图书，无需续借")

                by_id = {int(lv["loanId"]): lv for lv in loans if lv.get("loanId") is not None}
                if loan_ids:
                    missing = [lid for lid in loan_ids if lid not in by_id]
                    if missing:
                        raise InvalidArgumentError(f"未在当前在借列表中找到 loanId：{missing}")
                    targets = [by_id[lid] for lid in loan_ids]
                else:
                    targets = loans

                target_ids = [int(t["loanId"]) for t in targets]
                preview = {
                    "action": "renew",
                    "loanIds": target_ids,
                    "books": [
                        {
                            "loanId": t["loanId"],
                            "title": t["title"],
                            "barcode": t["barcode"],
                            "dueDate": t["dueDate"],
                        }
                        for t in targets
                    ],
                }
                if dry_run:
                    return self.envelope(
                        dryRun=True,
                        executed=False,
                        preview=preview,
                        hint="已整理好待续借图书（尚未提交）。待用户确认后传 dryRun=false 执行续借。",
                    )

                res = self._lib_api(jar, "/find/lendbook/reNew", method="POST", payload={"loanIds": target_ids}, allow_fail=True)
                refreshed = parse_loan_items(
                    self._lib_api(jar, "/find/loanInfo/loanList", method="POST", payload={"page": 1, "rows": 50}),
                    is_history=False,
                )
                return self.envelope(
                    dryRun=False,
                    executed=bool(res.get("success")),
                    action="renew",
                    serverMessage=str(res.get("message") or ""),
                    result=res.get("data"),
                    currentLoans=refreshed["items"],
                )

            # cancel_request
            if request_id is None or request_id <= 0:
                raise InvalidArgumentError("action=cancel_request 时必须提供有效的 requestId")
            rq_raw = self._lib_api(jar, "/find/subtenancy/requestManager", method="POST", payload={"page": 1, "rows": 50})
            rq_items = parse_request_items(rq_raw)["items"]
            target = next((r for r in rq_items if r.get("requestId") == request_id), None)
            if not target:
                raise InvalidArgumentError(f"未在预约/委托列表中找到 requestId={request_id}")
            if target["statusCode"] in ("2", "3", "4"):
                raise InvalidArgumentError(f"该预约请求（{request_id}）当前状态为「{target['status']}」，无需或无法取消")

            preview = {
                "action": "cancel_request",
                "requestId": request_id,
                "title": target["title"],
                "pickupLocation": target["pickupLocation"],
                "currentStatus": target["status"],
            }
            if dry_run:
                return self.envelope(
                    dryRun=True,
                    executed=False,
                    preview=preview,
                    hint="已核对取消预约信息（尚未执行）。待用户确认后传 dryRun=false 执行。",
                )

            res = self._lib_api(
                jar,
                "/find/subtenancy/requestCancel",
                method="GET",
                payload={"requestId": request_id},
                allow_fail=True,
            )
            return self.envelope(
                dryRun=False,
                executed=bool(res.get("success")),
                action="cancel_request",
                requestId=request_id,
                serverMessage=str(res.get("message") or ""),
            )

        return self.authenticated(run)
