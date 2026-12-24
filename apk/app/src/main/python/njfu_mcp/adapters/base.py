"""校园子系统适配器基类：统一封装会话续期、请求处理与响应信封。"""

from __future__ import annotations

import http.cookiejar
import json
import time
from typing import Any, Callable, Optional, TypeVar
import urllib.parse
import urllib.request

from ..auth import UiaAuthManager
from ..errors import AuthExpiredError, NjfuError, SchemaChangedError
from ..http_client import HTTP_TIMEOUT, HttpResponse, build_opener, fetch_url

T = TypeVar("T")


def utc_local_now_iso() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S%z")


class CampusAdapter:
    """所有南林校园子系统适配器的统一抽象基类。"""

    system_id: str = "campus"
    origin: str = ""
    domain: str = ""
    service_url: str = ""
    requires_intranet: bool = False

    def __init__(
        self,
        auth: UiaAuthManager,
        *,
        origin: Optional[str] = None,
        service_url: Optional[str] = None,
        opener_factory=None,
    ) -> None:
        self.auth = auth
        if origin is not None:
            self.origin = origin.rstrip("/")
        if service_url is not None:
            self.service_url = service_url
        self._opener_factory = opener_factory or build_opener

    def envelope(self, **fields: Any) -> dict[str, Any]:
        """所有适配器对外返回的标准成功信封。"""
        out: dict[str, Any] = {
            "ok": True,
            "source": self.system_id,
            "fetchedAt": utc_local_now_iso(),
        }
        out.update(fields)
        return out

    def is_unauthenticated(self, res: HttpResponse) -> bool:
        """子类可覆写以补充本系统特有的未登录页特征。"""
        if res.status == 401:
            return True
        if "uia.njfu.edu.cn/authserver/login" in res.url:
            return True
        return False

    def request_raw(
        self,
        jar: http.cookiejar.CookieJar,
        path_or_url: str,
        *,
        method: str = "GET",
        form_data: Optional[dict[str, str]] = None,
        headers: Optional[dict[str, str]] = None,
        referer: Optional[str] = None,
        timeout: int = HTTP_TIMEOUT,
        check_maintenance: bool = True,
    ) -> HttpResponse:
        url = path_or_url if path_or_url.startswith(("http://", "https://")) else (self.origin + path_or_url)
        body = urllib.parse.urlencode(form_data).encode("utf-8") if form_data is not None else None
        req_headers = {
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        }
        if referer:
            req_headers["Referer"] = referer if referer.startswith(("http://", "https://")) else (self.origin + referer)
        if body is not None:
            req_headers["Content-Type"] = "application/x-www-form-urlencoded"
        if headers:
            req_headers.update(headers)

        req = urllib.request.Request(url, data=body, headers=req_headers, method=method.upper())
        op = self._opener_factory(jar, follow_redirects=True)
        res = fetch_url(
            op,
            req,
            timeout=timeout,
            system=self.system_id,
            check_maintenance=check_maintenance,
            intranet_hint=self.requires_intranet,
        )
        if self.is_unauthenticated(res):
            raise AuthExpiredError(f"{self.system_id} 会话失效，需续期", http_status=res.status, system=self.system_id)
        if res.status == 403:
            raise NjfuError("校园服务拒绝当前访问，未证实登录失效", kind="access_denied",
                            http_status=403, system=self.system_id)
        if 400 <= res.status < 500:
            raise SchemaChangedError(f"校园查询未成功（HTTP {res.status}）",
                                     http_status=res.status, system=self.system_id)
        return res

    def request_json(
        self,
        jar: http.cookiejar.CookieJar,
        path_or_url: str,
        *,
        method: str = "GET",
        form_data: Optional[dict[str, str]] = None,
        headers: Optional[dict[str, str]] = None,
        referer: Optional[str] = None,
        timeout: int = HTTP_TIMEOUT,
    ) -> Any:
        merged_headers = {"Accept": "application/json, text/plain, */*"}
        if headers:
            merged_headers.update(headers)
        res = self.request_raw(
            jar,
            path_or_url,
            method=method,
            form_data=form_data,
            headers=merged_headers,
            referer=referer,
            timeout=timeout,
        )
        try:
            return json.loads(res.text)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(
                f"{self.system_id} 接口未返回合法 JSON",
                http_status=res.status,
                system=self.system_id,
                detail=res.text[:200],
            ) from e

    def authenticated(self, action: Callable[[http.cookiejar.CookieJar], T]) -> T:
        return self.auth.run_authenticated(
            service_url=self.service_url,
            system=self.system_id,
            action=action,
            domain_hint=self.domain or None,
        )  # type: ignore[return-value]
