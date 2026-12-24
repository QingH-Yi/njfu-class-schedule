"""公共 HTTP 传输层：超时、温和限速、重定向控制、维护页与内网限制识别。"""

from __future__ import annotations

from dataclasses import dataclass
import http.cookiejar
import io
import json
import re
import socket
import ssl
import threading
import time
from typing import Optional
import urllib.error
import urllib.parse
import urllib.request
import urllib.response

from .errors import IntranetRequiredError, MaintenanceError, NetworkError, NjfuError, RateLimitedError
from . import jwxt_pacing

USER_AGENT = (
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

HTTP_TIMEOUT = 20
LOGIN_TIMEOUT = 25
PROBE_TIMEOUT = 8
MIN_HOST_INTERVAL_SECONDS = 0.2

MAINT_PAT = re.compile(
    r"系统维护|维护中|系统升级|正在维护|暂停服务|暂停访问|暂时无法|无法访问|"
    r"服务不可用|系统繁忙|数据库(?:连接|维护)|请稍后(?:再)?(?:试|访问)|"
    r"Service\s+(?:Temporarily\s+)?Unavailable|Bad\s*Gateway|Gateway\s*Time-?out|"
    r"Internal\s*Server\s*Error|currently\s+unavailable|"
    r"<title>[^<]*\b(?:502|503|504)\b|\b(?:502|503|504)\s+(?:Bad|Service|Gateway|Error)\b|"
    r"under\s+maintenance",
    re.I,
)

INTRANET_PAT = re.compile(
    r"仅限校内访问|校内网访问|请使用\s*VPN|webvpn\.njfu\.edu\.cn|非校内IP|禁止校外访问",
    re.I,
)

_TITLE_RE = re.compile(r"<title[^>]*>(.*?)</title>", re.I | re.S)

_RATE_LOCK = threading.Lock()
_LAST_HOST_TS: dict[str, float] = {}


def _throttle_host(url: str, min_interval: float) -> None:
    """对同一学校域名做进程内温和限速，避免连续突刺请求。"""
    if min_interval <= 0:
        return
    host = urllib.parse.urlparse(url).hostname or ""
    if not host:
        return
    with _RATE_LOCK:
        now = time.monotonic()
        prev = _LAST_HOST_TS.get(host, 0.0)
        wait = min_interval - (now - prev)
        if wait > 0:
            time.sleep(wait)
            now = time.monotonic()
        _LAST_HOST_TS[host] = now


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


@dataclass
class HttpResponse:
    status: int
    url: str
    headers: dict[str, str]
    body: bytes

    @property
    def text(self) -> str:
        return self.body.decode("utf-8", "replace")


def match_maintenance(text: str) -> Optional[str]:
    """精准识别维护页，避免把正常大页面里的「系统升级维护通知」新闻误判为维护。"""
    if not text:
        return None
    title_m = _TITLE_RE.search(text)
    if title_m:
        t_hit = MAINT_PAT.search(title_m.group(1))
        if t_hit:
            return t_hit.group(0)
    if len(text) > 15000:
        return None
    stripped = re.sub(r"(?is)<(script|style)[^>]*>.*?</\1>", " ", text)
    stripped = re.sub(r"<[^>]+>", " ", stripped)
    stripped = re.sub(r"\s+", " ", stripped).strip()
    if len(stripped) > 1200:
        return None
    m = MAINT_PAT.search(stripped)
    return m.group(0) if m else None


def match_intranet_only(text: str) -> Optional[str]:
    if not text or len(text) > 20000:
        return None
    m = INTRANET_PAT.search(text)
    return m.group(0) if m else None


class CampusTransport(urllib.request.BaseHandler):
    """Android: preserve the registered CAS service ID but use TLS on the wire."""
    handler_order = 100

    def https_request(self, req):
        url = urllib.parse.urlsplit(req.full_url)
        library = {"findnjfu.libsp.cn", "unified-auth.chaoxing.com"}
        if url.username is not None or not (
            (url.hostname or "").endswith(".njfu.edu.cn") or url.hostname in library
        ):
            raise NetworkError("请使用学校的 HTTPS 服务")
        return req

    def http_request(self, req):
        self.https_request(req)
        req.full_url = "https:" + req.full_url[5:]
        return req


class _AcademicHTTPS(urllib.request.HTTPSHandler):
    """At the physical HTTPS hop, so urllib redirects cannot skip the shared lane."""
    def https_open(self, req):
        deadline = jwxt_pacing.READ_DEADLINE.get()
        generation = jwxt_pacing.READ_GENERATION.get()
        send = super().https_open
        pacer = jwxt_pacing.PACER
        if generation is not None:
            pacer.check_read(generation)
        if deadline is None:
            return send(req)
        if urllib.parse.urlsplit(req.full_url).hostname != "jwxt.njfu.edu.cn":
            pacer.check_read(generation)
            return send(req)
        def perform():
            left = deadline - pacer.clock()
            if left <= 0:
                raise NjfuError("教务查询等待超时",kind="academic_busy",system="jwxt")
            req.timeout = min(req.timeout, left) if isinstance(req.timeout,(int,float)) else left
            with send(req) as response:
                code, headers = response.code, response.info()
                if code == 429:
                    raise pacer.cool(headers.get("Retry-After"))
                if code == 503 and headers.get("Retry-After"):
                    raise pacer.cool(headers.get("Retry-After"), reason=jwxt_pacing.AcademicUnavailable)
                body = response.read()
                # The JWXT gateway can use HTTP 200 for application-level 429.
                if code == 200 and b"429" in body and body.lstrip(b"\xef\xbb\xbf \t\r\n").startswith(b"{"):
                    try:
                        data = json.loads(body)
                    except (ValueError,UnicodeError):
                        data = None
                    if isinstance(data,dict) and any(str(data.get(k,"")).strip()=="429" for k in ("code","status","statusCode")):
                        raise pacer.cool(headers.get("Retry-After"))
                # JWXT callers already buffer the body. Release the network lane before
                # urllib's normal cookie/error/redirect processing, including recursive open().
                out = urllib.response.addinfourl(io.BytesIO(body), headers, response.geturl(), code)
                out.msg = response.msg
                return out
        return pacer.send(deadline, perform, generation=generation)


def build_opener(
    jar: Optional[http.cookiejar.CookieJar] = None,
    *,
    follow_redirects: bool = True,
    ssl_context: Optional[ssl.SSLContext] = None,
) -> urllib.request.OpenerDirector:
    handlers: list[urllib.request.BaseHandler] = [CampusTransport()]
    if jar is not None:
        handlers.append(urllib.request.HTTPCookieProcessor(jar))
    if not follow_redirects:
        handlers.append(NoRedirectHandler())
    handlers.append(_AcademicHTTPS(context=ssl_context or ssl.create_default_context()))
    op = urllib.request.build_opener(*handlers)
    op.addheaders = [
        ("User-Agent", USER_AGENT),
        ("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8"),
    ]
    return op


def fetch_url(
    opener: urllib.request.OpenerDirector,
    req: urllib.request.Request | str,
    *,
    timeout: int = HTTP_TIMEOUT,
    system: str = "campus",
    allow_redirect_codes: bool = False,
    check_maintenance: bool = True,
    intranet_hint: bool = False,
    throttle_seconds: float = MIN_HOST_INTERVAL_SECONDS,
) -> HttpResponse:
    """统一执行 HTTP 请求并将传输异常、5xx 维护页、内网限制翻译为标准错误。"""
    target_url = req.full_url if isinstance(req, urllib.request.Request) else str(req)
    _throttle_host(target_url, throttle_seconds)

    try:
        with opener.open(req, timeout=timeout) as resp:
            body = resp.read()
            headers = {k.lower(): v for k, v in resp.headers.items()}
            res = HttpResponse(status=resp.status, url=resp.geturl(), headers=headers, body=body)
    except urllib.error.HTTPError as e:
        headers = {k.lower(): v for k, v in e.headers.items()} if e.headers else {}
        body = b""
        try:
            body = e.read()
        except Exception:
            pass
        if allow_redirect_codes and e.code in (301, 302, 303, 307, 308):
            return HttpResponse(status=e.code, url=getattr(e, "url", target_url), headers=headers, body=body)
        text = body.decode("utf-8", "replace")
        if e.code == 429:
            raise RateLimitedError("校园服务限制请求频率，请稍后再试", http_status=429, system=system) from e
        if 500 <= e.code <= 599:
            raise MaintenanceError(
                f"{system} 返回 HTTP {e.code}（疑似维护或过载）",
                http_status=e.code,
                system=system,
                detail=text[:300],
            ) from e
        hit = match_intranet_only(text)
        if hit:
            raise IntranetRequiredError(
                f"{system} 限制校外访问（{hit}）",
                http_status=e.code,
                system=system,
            ) from e
        return HttpResponse(status=e.code, url=getattr(e, "url", target_url), headers=headers, body=body)
    except (urllib.error.URLError, ssl.SSLError, TimeoutError, socket.timeout, ConnectionError, OSError) as e:
        reason = getattr(e, "reason", None) or e
        if intranet_hint:
            raise IntranetRequiredError(
                f"{system} 无法直连（可能仅限校园网/WebVPN）",
                system=system,
                detail=f"{type(e).__name__}: {reason}",
            ) from e
        raise NetworkError(
            f"{system} 网络连接失败：{reason}",
            system=system,
            detail=f"{type(e).__name__}: {reason}",
        ) from e

    if check_maintenance:
        text = res.text
        hit = match_maintenance(text)
        if hit:
            raise MaintenanceError(
                f"{system} 返回维护或异常页（{hit}）",
                http_status=res.status,
                system=system,
                detail=text[:300],
            )
        ihit = match_intranet_only(text)
        if ihit:
            raise IntranetRequiredError(
                f"{system} 提示仅限校内访问（{ihit}）",
                http_status=res.status,
                system=system,
            )
    return res
