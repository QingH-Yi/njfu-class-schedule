"""融合门户只读适配器（ehall.njfu.edu.cn）：一卡通余额、通知公告与公开入口诊断。"""

from __future__ import annotations

import datetime
import html as htmllib
import http.cookiejar
import json
import re
import time
from typing import Any, Optional
import urllib.parse

from ..auth import EHALL_SERVICE, UiaAuthManager
from ..errors import AuthExpiredError, InvalidArgumentError, MaintenanceError, NetworkError, NjfuError, SchemaChangedError
from ..http_client import HttpResponse, PROBE_TIMEOUT, fetch_url
from .base import CampusAdapter, utc_local_now_iso

EHALL_ORIGIN = "https://ehall.njfu.edu.cn"
EHALL_DOMAIN = "ehall.njfu.edu.cn"
EHALL_HOME = "/sopcb/"

_P_COMMON = "YXM9MSZwPTEmbT1OJg__"
_P_PORTAL = "YXM9MiZ0PTUmZD0xMzMmcD0xJmY9NDQmbT1OJg__"

CAMPUS_ENDPOINTS = (
    {"id": "uia", "name": "统一身份认证", "url": "https://uia.njfu.edu.cn/authserver/login"},
    {"id": "jwxt", "name": "教务系统", "url": "https://jwxt.njfu.edu.cn/"},
    {"id": "ehall", "name": "融合门户", "url": "https://ehall.njfu.edu.cn/"},
    {"id": "zhxg", "name": "智慧学工", "url": "https://zhxgxt.njfu.edu.cn/swms/ehall/home/home.html"},
    {"id": "webvpn", "name": "WebVPN", "url": "https://webvpn.njfu.edu.cn/"},
    {"id": "lib", "name": "图书馆", "url": "https://lib.njfu.edu.cn/"},
    {"id": "tyb", "name": "体育美育部", "url": "https://tyb.njfu.edu.cn/"},
)


def _clean(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    return re.sub(r"\s+", " ", htmllib.unescape(txt)).strip()


def _format_ms_ts(raw_ts: Any) -> str:
    try:
        ms = int(str(raw_ts).strip())
        if ms <= 0:
            return ""
        dt = datetime.datetime.fromtimestamp(ms / 1000.0)
        return dt.strftime("%Y-%m-%d %H:%M")
    except (ValueError, OSError, OverflowError):
        return ""


def parse_card_info_payload(payload: Any) -> dict[str, Any]:
    if not isinstance(payload, dict) or str(payload.get("result")) != "1":
        raise SchemaChangedError("一卡通余额接口返回异常结构", system="ehall", detail=str(payload)[:200])
    outer = payload.get("data")
    if not isinstance(outer, dict):
        raise SchemaChangedError("一卡通余额响应缺少 data 对象", system="ehall")
    inner = outer.get("data") if isinstance(outer.get("data"), dict) else {}
    balance = inner.get("balance")
    if balance is None:
        raise SchemaChangedError("一卡通余额响应缺少 balance 字段", system="ehall", detail=str(outer)[:200])
    return {
        "balance": float(balance),
        "currency": "CNY",
        "cardPortalUrl": str(outer.get("url") or ""),
        "message": str(outer.get("msg") or ""),
    }


def parse_articles_payload(payload: Any, *, site_name: str = "", column_name: str = "") -> dict[str, Any]:
    if not isinstance(payload, dict) or str(payload.get("result")) != "1":
        raise SchemaChangedError("融合门户资讯/通知接口返回异常结构", system="ehall", detail=str(payload)[:200])
    data = payload.get("data") if isinstance(payload.get("data"), dict) else {}
    raw_articles = data.get("articles") if isinstance(data.get("articles"), list) else []
    items: list[dict[str, Any]] = []
    for a in raw_articles:
        if not isinstance(a, dict):
            continue
        url = str(a.get("articleUrl") or a.get("linkUrl") or "").strip()
        items.append(
            {
                "id": a.get("id"),
                "title": str(a.get("title") or "").strip(),
                "publishedAt": _format_ms_ts(a.get("publishTimestamp")),
                "author": str(a.get("author") or "").strip(),
                "from": str(a.get("from") or site_name or "").strip(),
                "url": url,
            }
        )
    return {
        "siteName": site_name,
        "columnName": column_name,
        "columnUrl": str(data.get("columnLinkUrl") or ""),
        "total": int(data.get("count") or len(items)),
        "count": len(items),
        "items": items,
    }


class EhallAdapter(CampusAdapter):
    """融合门户与公开入口诊断适配器。"""

    system_id = "ehall"
    origin = EHALL_ORIGIN
    domain = EHALL_DOMAIN
    service_url = EHALL_SERVICE
    requires_intranet = False

    def __init__(
        self,
        auth: UiaAuthManager,
        *,
        origin: str = EHALL_ORIGIN,
        service_url: str = EHALL_SERVICE,
        opener_factory=None,
    ) -> None:
        super().__init__(auth, origin=origin, service_url=service_url, opener_factory=opener_factory)

    def is_unauthenticated(self, res: HttpResponse) -> bool:
        if super().is_unauthenticated(res):
            return True
        # 未认证时部分接口会跳回登录页 HTML 而非 JSON
        if res.text.lstrip().startswith("<") and "uia.njfu.edu.cn/authserver/login" in res.text:
            return True
        return False

    def _ehall_json(self, jar: http.cookiejar.CookieJar, path: str, params: Optional[dict[str, Any]] = None) -> Any:
        url = path
        if params:
            sep = "&" if "?" in url else "?"
            url += sep + urllib.parse.urlencode(params)
        return self.request_json(
            jar,
            url,
            method="GET",
            referer=self.origin + "/",
            headers={"X-Requested-With": "XMLHttpRequest"},
        )

    def get_card_balance(self, *, include_summary: bool = False) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            raw = self._ehall_json(jar, "/customize/njfu/card/getCardInfo", {"_p": _P_COMMON})
            parsed = parse_card_info_payload(raw)
            if include_summary:
                try:
                    bk = self._ehall_json(jar, "/customize/njfu/book/getBookBorrowingInfo", {"_p": _P_COMMON})
                    if isinstance(bk, dict) and isinstance(bk.get("data"), dict):
                        parsed["borrowedBooks"] = bk["data"].get("total", 0)
                        parsed["libraryUrl"] = bk["data"].get("url", "")
                except Exception:
                    pass
                try:
                    wk = self._ehall_json(jar, "/customize/njfu/jxz/getJxz", {"_p": _P_COMMON})
                    if isinstance(wk, dict) and isinstance(wk.get("data"), dict):
                        parsed["semester"] = wk["data"].get("xnxq", "")
                        parsed["currentWeek"] = wk["data"].get("zc", "")
                except Exception:
                    pass
            return self.envelope(**parsed)

        return self.authenticated(action)

    def _load_sites_and_columns(self, jar: http.cookiejar.CookieJar) -> list[dict[str, Any]]:
        res = self._ehall_json(jar, "/sopplus/mobile/queryAllSiteAndColumn.mo")
        if not isinstance(res, dict) or not isinstance(res.get("data"), list):
            raise SchemaChangedError("融合门户站点栏目接口返回异常结构", system="ehall")
        return res["data"]

    def get_notices(
        self,
        *,
        scope: str = "dept",
        site: str = "",
        column: str = "",
        limit: int = 10,
    ) -> dict[str, Any]:
        if scope not in ("dept", "school", "columns"):
            raise InvalidArgumentError("scope 仅支持 dept / school / columns")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            sites = self._load_sites_and_columns(jar)

            if scope == "columns":
                kw_s = site.strip().lower()
                out_sites = []
                for s in sites:
                    sname = str(s.get("siteName") or "")
                    if kw_s and kw_s not in sname.lower():
                        continue
                    cols = [
                        {"columnId": str(c.get("columnId") or ""), "columnName": str(c.get("columnName") or "")}
                        for c in (s.get("columns") or [])
                    ]
                    out_sites.append({"siteId": str(s.get("siteId") or ""), "siteName": sname, "columns": cols})
                return self.envelope(scope="columns", count=len(out_sites), sites=out_sites)

            target_site_kw = site.strip()
            target_col_kw = column.strip()

            if scope == "dept" and not target_site_kw:
                # 自动从融合门户 loginInfo 读取当前学生所属学院
                try:
                    uinfo = self._ehall_json(jar, "/sopplus/_web/portal/api/user/loginInfo.rst", {"_p": _P_COMMON})
                    if isinstance(uinfo, dict) and isinstance(uinfo.get("data"), dict):
                        target_site_kw = str(uinfo["data"].get("userDept") or "").strip()
                except Exception:
                    pass
                if not target_col_kw:
                    target_col_kw = "通知"
            elif scope == "school":
                if not target_site_kw:
                    target_site_kw = "南京林业大学"
                if not target_col_kw:
                    target_col_kw = "南林要闻"

            # 匹配站点
            chosen_site = None
            for s in sites:
                sname = str(s.get("siteName") or "")
                if target_site_kw and (target_site_kw in sname or sname in target_site_kw):
                    chosen_site = s
                    break
            if chosen_site is None and target_site_kw:
                # 兜底按前缀子串匹配（如院系含顿号全称）
                short_kw = re.split(r"[、,，\s]", target_site_kw)[0]
                for s in sites:
                    if short_kw and short_kw in str(s.get("siteName") or ""):
                        chosen_site = s
                        break
            if chosen_site is None:
                chosen_site = sites[0] if sites else None
            if not chosen_site:
                raise SchemaChangedError("未找到可用的融合门户站点配置", system="ehall")

            # 匹配栏目
            cols = chosen_site.get("columns") or []
            chosen_col = None
            if target_col_kw:
                for c in cols:
                    if target_col_kw in str(c.get("columnName") or ""):
                        chosen_col = c
                        break
            if chosen_col is None and cols:
                chosen_col = cols[0]
            if not chosen_col:
                raise SchemaChangedError(f"站点「{chosen_site.get('siteName')}」下没有可用栏目", system="ehall")

            raw = self._ehall_json(
                jar,
                "/mnews/mobile/getPortalArticleList16.rst",
                {
                    "_p": _P_PORTAL,
                    "siteId": str(chosen_site["siteId"]),
                    "columnId": str(chosen_col["columnId"]),
                    "beginIndex": "0",
                    "pageSize": str(max(1, min(50, limit))),
                },
            )
            parsed = parse_articles_payload(
                raw,
                site_name=str(chosen_site.get("siteName") or ""),
                column_name=str(chosen_col.get("columnName") or ""),
            )
            return self.envelope(scope=scope, siteId=str(chosen_site["siteId"]), columnId=str(chosen_col["columnId"]), **parsed)

        return self.authenticated(action)

    def probe_systems(self) -> dict[str, Any]:
        op = self._opener_factory(None, follow_redirects=False)
        results: list[dict[str, Any]] = []
        for ep in CAMPUS_ENDPOINTS:
            t0 = time.monotonic()
            item: dict[str, Any] = {"id": ep["id"], "name": ep["name"], "url": ep["url"]}
            try:
                res = fetch_url(
                    op,
                    ep["url"],
                    timeout=PROBE_TIMEOUT,
                    system=ep["id"],
                    allow_redirect_codes=True,
                    check_maintenance=True,
                    throttle_seconds=0.0,
                )
                item.update(
                    {
                        "status": "ok",
                        "httpStatus": res.status,
                        "location": res.headers.get("location") or None,
                        "latencyMs": round((time.monotonic() - t0) * 1000),
                    }
                )
            except MaintenanceError as e:
                item.update(
                    {
                        "status": "maintenance",
                        "httpStatus": e.http_status,
                        "message": e.message,
                        "latencyMs": round((time.monotonic() - t0) * 1000),
                    }
                )
            except (NetworkError, NjfuError) as e:
                item.update(
                    {
                        "status": e.kind,
                        "message": e.message,
                        "latencyMs": round((time.monotonic() - t0) * 1000),
                    }
                )
            results.append(item)

        return {
            "ok": all(r["status"] == "ok" for r in results),
            "source": "probe",
            "fetchedAt": utc_local_now_iso(),
            "systems": results,
        }
