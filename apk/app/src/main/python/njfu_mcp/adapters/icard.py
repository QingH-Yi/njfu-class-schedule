"""校园一卡通管理系统适配器（icard.njfu.edu.cn）：卡账户、收支统计与账单明细。"""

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

ICARD_ORIGIN = "https://icard.njfu.edu.cn"
ICARD_DOMAIN = "icard.njfu.edu.cn"
ICARD_SSO_URL = (
    "https://icard.njfu.edu.cn/berserker-auth/cas/login/wisedu?"
    "targetUrl=https%3A%2F%2Ficard.njfu.edu.cn%2Fberserker-base%2Fredirect"
    "%3Furl%3Dhttps%253A%252F%252Ficard.njfu.edu.cn%252Fcampus-card-pc%252FcampusCard"
    "%253Fname%253DcampusCard%2526visitor%253D0%2526appId%253D14%2526synAccessSource%253Dpc"
    "%2526source%253Dpc%2526type%253Dapp%26type%3Durl"
)

_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")

_BILL_TYPE_MAP = {
    "all": "",
    "consume": "1",
    "recharge": "2",
    "refund": "3",
    "qr": "4",
}


def _decode_jwt_exp(token: str) -> float:
    parts = (token or "").split(".")
    if len(parts) != 3:
        return time.time() + 1800
    payload = parts[1] + "=" * (-len(parts[1]) % 4)
    try:
        obj = json.loads(base64.urlsafe_b64decode(payload.encode("ascii")).decode("utf-8", "replace"))
        if isinstance(obj, dict) and obj.get("exp"):
            return float(obj["exp"])
    except Exception:
        pass
    return time.time() + 1800


def _fen_to_yuan(val: Any) -> float:
    try:
        return round(float(val or 0) / 100.0, 2)
    except (TypeError, ValueError):
        return 0.0


def _mask_bank_card(val: Any) -> str:
    s = re.sub(r"\s+", "", str(val or ""))
    if len(s) >= 10:
        return s[:4] + "****" + s[-4:]
    return s


def parse_icard_account(payload: Any) -> dict[str, Any]:
    """解析 /berserker-app/ykt/tsm/queryCurrentCard，金额统一换算为元并脱敏银行卡与凭证。"""
    if not isinstance(payload, dict) or payload.get("code") != 200:
        raise SchemaChangedError("一卡通账户接口返回异常", system="icard", detail=str(payload)[:200])
    cards = (payload.get("data") or {}).get("card") if isinstance(payload.get("data"), dict) else None
    if not isinstance(cards, list) or not cards:
        raise SchemaChangedError("一卡通账户接口未返回卡片信息", system="icard")
    c = cards[0] if isinstance(cards[0], dict) else {}
    lost = int(c.get("lostflag") or 0) == 1
    frozen = int(c.get("freezeflag") or 0) == 1
    status = "已挂失" if lost else ("已冻结" if frozen else "正常")
    return {
        "cardName": str(c.get("cardname") or "").strip(),
        "status": status,
        "lost": lost,
        "frozen": frozen,
        "balance": _fen_to_yuan(c.get("elec_accamt")),
        "unsettledAmount": _fen_to_yuan(c.get("unsettle_amount")),
        "dbBalance": _fen_to_yuan(c.get("db_balance")),
        "currency": "CNY",
        "autoTransferEnabled": int(c.get("autotrans_flag") or 0) == 1,
        "autoTransferAmount": _fen_to_yuan(c.get("autotrans_amt")),
        "singleLimit": _fen_to_yuan(c.get("singlelimit")),
        "dailyLimit": _fen_to_yuan(c.get("daycostlimit")),
        "bankCard": _mask_bank_card(c.get("bankacc")),
        "createdDate": str(c.get("createdate") or "").strip(),
    }


def parse_icard_bills(payload: Any) -> dict[str, Any]:
    """解析 /berserker-search/search/personal/turnover 账单流水（所有金额换算为元）。"""
    if not isinstance(payload, dict) or not payload.get("success"):
        raise SchemaChangedError("一卡通账单接口返回异常", system="icard", detail=str(payload)[:200])
    d = payload.get("data") if isinstance(payload.get("data"), dict) else {}
    records = d.get("records") if isinstance(d.get("records"), list) else []
    items: list[dict[str, Any]] = []
    for r in records:
        if not isinstance(r, dict):
            continue
        tran_code = str(r.get("tranCode") or "").strip()
        type_id = str(r.get("typeId") or "").strip()
        turnover_type = str(r.get("turnoverType") or "").strip()
        pay_name = str(r.get("payName") or "").strip()
        resume = str(r.get("resume") or "").strip()
        is_income = (
            type_id in ("2", "3")
            or any(k in (turnover_type + pay_name + resume) for k in ("充值", "补助", "退款", "圈存", "转入"))
        )
        items.append(
            {
                "orderId": str(r.get("orderId") or "").strip(),
                "serialNo": r.get("fromJnNumber"),
                "time": str(r.get("jndatetimeStr") or r.get("effectdateStr") or "").strip(),
                "effectTime": str(r.get("effectdateStr") or "").strip(),
                "direction": "income" if is_income else "expense",
                "amount": _fen_to_yuan(r.get("tranamt")),
                "fee": _fen_to_yuan(r.get("feeAmt")),
                "balanceAfter": _fen_to_yuan(r.get("cardBalance") if r.get("cardBalance") is not None else r.get("ebagamt")),
                "currency": "CNY",
                "merchant": str(r.get("toMerchant") or "").strip(),
                "summary": resume,
                "category": turnover_type or pay_name,
                "payMethod": pay_name,
                "typeId": type_id,
                "tranCode": tran_code,
                "location": str(r.get("locationName") or "").strip(),
                "posCode": r.get("posCode"),
                "remark": str(r.get("remark") or "").strip(),
            }
        )
    return {
        "total": int(d.get("total") or len(items)),
        "page": int(d.get("current") or 1),
        "pageSize": int(d.get("size") or len(items)),
        "pages": int(d.get("pages") or 1),
        "count": len(items),
        "items": items,
    }


def parse_icard_stats(payload: Any) -> dict[str, float]:
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), dict):
        return {"income": 0.0, "expenses": 0.0}
    d = payload["data"]
    return {
        "income": _fen_to_yuan(d.get("income")),
        "expenses": _fen_to_yuan(d.get("expenses")),
    }


def _validate_date(val: str, name: str) -> str:
    s = (val or "").strip()
    if not _DATE_RE.match(s):
        raise InvalidArgumentError(f"{name} 格式须为 YYYY-MM-DD（例如 2026-12-01）")
    try:
        datetime.date.fromisoformat(s)
    except ValueError as e:
        raise InvalidArgumentError(f"{name} 不是合法日期：{s}") from e
    return s


class IcardAdapter(CampusAdapter):
    """南京林业大学一卡通管理系统（icard.njfu.edu.cn）只读适配器。"""

    system_id = "icard"
    origin = ICARD_ORIGIN
    domain = ICARD_DOMAIN
    service_url = EHALL_SERVICE
    requires_intranet = False

    def __init__(self, auth: UiaAuthManager, *, origin: str = ICARD_ORIGIN, opener_factory=None) -> None:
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
        u = ICARD_SSO_URL
        last = None
        for _ in range(14):
            r = fetch_url(op, u, timeout=HTTP_TIMEOUT, system="icard", allow_redirect_codes=True, check_maintenance=False)
            last = r
            loc = r.headers.get("location") or ""
            if "synjones-auth=" in loc:
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(loc).query)
                tok = (qs.get("synjones-auth") or [""])[0]
                if tok:
                    self._token = tok
                    self._token_exp = _decode_jwt_exp(tok)
                    return
            if r.status in (301, 302, 303, 307, 308) and loc:
                u = urllib.parse.urljoin(u, loc)
            else:
                break
        if last and ("uia.njfu.edu.cn/authserver/login" in last.url or 'id="fm1"' in last.text):
            raise AuthExpiredError("一卡通统一认证会话失效", system="icard")
        raise AuthExpiredError("一卡通系统未签发访问令牌（synjones-auth）", system="icard")

    def _get_json(self, jar: http.cookiejar.CookieJar, path: str, params: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        self._ensure_token(jar)
        op = self._opener_factory(jar, follow_redirects=True)
        full = self.origin.rstrip("/") + path
        if params:
            clean_p = {k: v for k, v in params.items() if v not in (None, "")}
            if clean_p:
                full += "?" + urllib.parse.urlencode(clean_p)
        req = urllib.request.Request(
            full,
            headers={
                "synjones-auth": f"bearer {self._token}",
                "Accept": "application/json, text/plain, */*",
                "Referer": f"{self.origin}/campus-card-pc/campusCard",
            },
        )
        res = fetch_url(op, req, timeout=HTTP_TIMEOUT, system="icard", check_maintenance=False)
        if res.status == 401:
            self._clear_token()
            raise AuthExpiredError("一卡通访问令牌已过期（HTTP 401）", system="icard")
        try:
            obj = json.loads(res.text)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(f"一卡通接口 {path} 未返回合法 JSON", system="icard", detail=res.text[:200]) from e
        if isinstance(obj, dict) and obj.get("code") == 401:
            self._clear_token()
            raise AuthExpiredError("一卡通会话过期（code=401）", system="icard")
        return obj

    def get_summary(self, *, date_from: str = "", date_to: str = "") -> dict[str, Any]:
        today = datetime.date.today()
        d_to = _validate_date(date_to, "dateTo") if date_to else today.isoformat()
        d_from = _validate_date(date_from, "dateFrom") if date_from else today.replace(day=1).isoformat()

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            card_raw = self._get_json(jar, "/berserker-app/ykt/tsm/queryCurrentCard")
            account = parse_icard_account(card_raw)
            stats_raw = self._get_json(
                jar,
                "/berserker-search/statistics/turnover/count",
                {"timeFrom": d_from, "timeTo": d_to},
            )
            stats = parse_icard_stats(stats_raw)
            types_raw = self._get_json(jar, "/berserker-search/search/turnoverType")
            types = [
                {"id": str(t.get("id") or ""), "name": str(t.get("name") or "").strip()}
                for t in (types_raw.get("data") or [])
                if isinstance(t, dict) and t.get("name")
            ]
            return self.envelope(
                account=account,
                period={"dateFrom": d_from, "dateTo": d_to},
                statistics={"currency": "CNY", **stats},
                billTypes=types,
            )

        return self.authenticated(action)

    def get_bills(
        self,
        *,
        date_from: str = "",
        date_to: str = "",
        bill_type: str = "all",
        page: int = 1,
        limit: int = 20,
    ) -> dict[str, Any]:
        today = datetime.date.today()
        d_to = _validate_date(date_to, "dateTo") if date_to else today.isoformat()
        d_from = _validate_date(date_from, "dateFrom") if date_from else (today - datetime.timedelta(days=30)).isoformat()
        if d_from > d_to:
            raise InvalidArgumentError("dateFrom 不能晚于 dateTo")
        type_id = _BILL_TYPE_MAP.get(bill_type, bill_type if bill_type.isdigit() else None)
        if type_id is None:
            raise InvalidArgumentError("type 仅支持 all / consume / recharge / refund / qr 或数字类型 ID")

        pg = max(1, page)
        ps = max(1, min(100, limit))

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            params: dict[str, Any] = {"timeFrom": d_from, "timeTo": d_to, "current": pg, "size": ps}
            if type_id:
                params["typeId"] = type_id
            raw = self._get_json(jar, "/berserker-search/search/personal/turnover", params)
            parsed = parse_icard_bills(raw)
            stats_raw = self._get_json(
                jar,
                "/berserker-search/statistics/turnover/count",
                {"timeFrom": d_from, "timeTo": d_to},
            )
            stats = parse_icard_stats(stats_raw)
            return self.envelope(
                period={"dateFrom": d_from, "dateTo": d_to},
                typeFilter=bill_type,
                statistics={"currency": "CNY", **stats},
                **parsed,
            )

        return self.authenticated(action)
