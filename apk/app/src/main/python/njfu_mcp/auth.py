"""统一身份认证（uia.njfu.edu.cn）会话管理：跨进程锁、防锁号熔断与双因子可信设备登录。"""

from __future__ import annotations

import getpass
import hashlib
import html as htmllib
import http.cookiejar
import json
import os
import platform
import re
import time
from typing import Any, Callable, Optional
import urllib.parse
import urllib.request

from .config import (
    ConfigPaths,
    atomic_write_json,
    auth_file_lock,
    ensure_config_dir,
    get_paths,
    load_auth_state,
    load_credential,
    load_json_safe,
    save_auth_state,
    save_credential,
)
from .errors import (
    AuthExpiredError,
    ChallengeRequiredError,
    CircuitOpenError,
    CredentialInvalidError,
    InvalidArgumentError,
    NjfuError,
    RateLimitedError,
    SchemaChangedError,
)
from .http_client import HttpResponse, LOGIN_TIMEOUT, build_opener, fetch_url
from .rsa_uia import DEFAULT_EXPONENT_HEX, DEFAULT_MODULUS_HEX, encrypt_password, extract_keypair_from_js

UIA_ORIGIN = "https://uia.njfu.edu.cn"
UIA_LOGIN_URL = f"{UIA_ORIGIN}/authserver/login"
UIA_LOGIN_JS_URL = f"{UIA_ORIGIN}/authserver/themes/sudy_njfu/js/login.js"
UIA_DOUBLE_SMS_URL = f"{UIA_ORIGIN}/authserver/smsLogin/sendSms_double"
EHALL_SERVICE = "https://ehall.njfu.edu.cn/sopcb/"
JWXT_SERVICE = "http://jwxt.njfu.edu.cn/"
ZHXG_SERVICE = "https://zhxgxt.njfu.edu.cn/swms/a/cas"

TGC_COOKIE_NAMES = ("TGC", "CASTGC")
# 密码重登前仅剔除短期会话 Cookie，保留可信设备 Cookie 与 CAS_FP
_EPHEMERAL_CAS_COOKIES = frozenset({"TGC", "CASTGC", "SESSION", "JSESSIONID"})
PENDING_2FA_TTL_SECONDS = 180
DEFAULT_PASSWORD_COOLDOWN_SECONDS = 3.0
DEFAULT_SMS_COOLDOWN_SECONDS = 30.0

_EXECUTION_RE = re.compile(
    r'<input[^>]*name=["\']execution["\'][^>]*value=["\']([^"\']+)["\']|'
    r'<input[^>]*value=["\']([^"\']+)["\'][^>]*name=["\']execution["\']',
    re.I | re.S,
)
_MSG_RE = re.compile(
    r'(?:id=["\'](?:msg1|swiSpan1|errorMsg|status)["\']|class=["\'][^"\']*authTips[^"\']*["\'])[^>]*>(.*?)</',
    re.I | re.S,
)
_CRED_ERR_PAT = re.compile(
    r"用户名或密码(?:错误|不正确)|密码(?:错误|不正确|有误)|账号或密码(?:错误|有误)|"
    r"Invalid\s+credentials|Bad\s+credentials|Authentication\s+failed|认证失败|用户名不存在",
    re.I,
)
_LOCKED_PAT = re.compile(
    r"锁定|冻结|尝试次数过多|已禁用|disabled|locked|too\s+many\s+attempts",
    re.I,
)
_CHALLENGE_PAT = re.compile(
    r"doubleSubmit|name=[\"']smsCode[\"']|双因子|更换设备|异地登录|短信验证码|"
    r"openDeviceTrustModal|trustDevice|trustOnce|检测到新的登录设备|"
    r"请输入验证码|验证码错误|动态口令|滑动验证|安全验证|二次验证|"
    r"checkactiveact\.html|首次登录.*修改密码|强制修改密码|请选择登录账号|chooseAccountModal",
    re.I,
)
_ACTIVE_OTP_INPUT_RE = re.compile(r'<input[^>]*id=["\']otpauthcode["\']', re.I)
_DOUBLE_SUBMIT_RE = re.compile(r'value=["\']doubleSubmit["\']|name=["\']smsCode["\']', re.I)
_DEVICE_TRUST_RE = re.compile(r"openDeviceTrustModal|trustDevice|casTrustDeviceView|检测到新的登录设备", re.I)


def _strip_tags(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    return re.sub(r"\s+", " ", htmllib.unescape(txt)).strip()


def _extract_execution(login_html: str) -> Optional[str]:
    m = _EXECUTION_RE.search(login_html or "")
    if not m:
        return None
    return m.group(1) or m.group(2)


def _extract_input_value(page_html: str, name: str) -> str:
    m = re.search(
        rf'<input[^>]*name\s*=\s*["\']{re.escape(name)}["\'][^>]*value\s*=\s*["\']([^"\']*)["\']|'
        rf'<input[^>]*value\s*=\s*["\']([^"\']*)["\'][^>]*name\s*=\s*["\']{re.escape(name)}["\']',
        page_html or "",
        re.I | re.S,
    )
    if not m:
        return ""
    return htmllib.unescape(m.group(1) if m.group(1) is not None else (m.group(2) or ""))


def _extract_error_messages(page_html: str) -> str:
    found: list[str] = []
    for m in _MSG_RE.finditer(page_html or ""):
        txt = _strip_tags(m.group(1))
        if txt and txt not in found:
            found.append(txt)
    return "；".join(found)


def _build_stable_cas_fp(paths: ConfigPaths) -> http.cookiejar.Cookie:
    """按 deviceFingerprint.js 格式生成本机稳定 CAS_FP Cookie。"""
    seed = f"{platform.node()}|{platform.machine()}|{paths.root}"
    canvas_hash = hashlib.sha256(seed.encode("utf-8")).hexdigest()[:14]
    fp_obj = {
        "canvasFingerprint": canvas_hash,
        "webglVendor": "Apple Inc.",
        "webglRenderer": f"Apple {platform.machine()}",
        "screenWidth": 1512,
        "screenHeight": 982,
        "cpuCores": os.cpu_count() or 8,
        "language": "zh-CN",
        "timezone": "Asia/Shanghai",
        "deviceMemory": 8,
    }
    val = urllib.parse.quote(json.dumps(fp_obj, separators=(",", ":")), safe="")
    return http.cookiejar.Cookie(
        version=0,
        name="CAS_FP",
        value=val,
        port=None,
        port_specified=False,
        domain="uia.njfu.edu.cn",
        domain_specified=False,
        domain_initial_dot=False,
        path="/authserver",
        path_specified=True,
        secure=True,
        expires=int(time.time()) + 86400 * 365,
        discard=False,
        comment=None,
        comment_url=None,
        rest={},
    )


def _copy_trusted_cookies(src: http.cookiejar.CookieJar, dst: http.cookiejar.CookieJar) -> None:
    """保留可信设备与指纹 Cookie，仅剥离会话态 TGC/SESSION。"""
    for c in src:
        if c.name in _EPHEMERAL_CAS_COOKIES or c.domain.lstrip(".").lower() == "jwxt.njfu.edu.cn":
            continue
        dst.set_cookie(c)


def _serialize_jar_cookies(jar: http.cookiejar.CookieJar) -> list[dict[str, Any]]:
    return [
        {
            "name": c.name,
            "value": c.value,
            "domain": c.domain,
            "path": c.path,
            "secure": bool(c.secure),
            "expires": c.expires,
        }
        for c in jar
    ]


def _restore_jar_cookies(items: list[dict[str, Any]], jar: http.cookiejar.CookieJar) -> None:
    for item in items:
        dom = str(item.get("domain") or "uia.njfu.edu.cn")
        exp = item.get("expires")
        ck = http.cookiejar.Cookie(
            version=0,
            name=str(item["name"]),
            value=str(item["value"]),
            port=None,
            port_specified=False,
            domain=dom,
            domain_specified=dom.startswith("."),
            domain_initial_dot=dom.startswith("."),
            path=str(item.get("path") or "/"),
            path_specified=True,
            secure=bool(item.get("secure", True)),
            expires=int(exp) if exp else None,
            discard=not bool(exp),
            comment=None,
            comment_url=None,
            rest={},
        )
        jar.set_cookie(ck)


class UiaAuthManager:
    """统一管理 uia.njfu.edu.cn 登录态、熔断器与各子系统 SSO 换票。"""

    def __init__(
        self,
        paths: Optional[ConfigPaths] = None,
        *,
        opener_factory: Optional[Callable[..., urllib.request.OpenerDirector]] = None,
        login_url: str = UIA_LOGIN_URL,
        login_js_url: str = UIA_LOGIN_JS_URL,
        double_sms_url: str = UIA_DOUBLE_SMS_URL,
        password_cooldown_seconds: float = DEFAULT_PASSWORD_COOLDOWN_SECONDS,
        sms_cooldown_seconds: float = DEFAULT_SMS_COOLDOWN_SECONDS,
    ) -> None:
        self.paths = paths or get_paths()
        self._opener_factory = opener_factory or build_opener
        self.login_url = login_url
        self.login_js_url = login_js_url
        self.double_sms_url = double_sms_url
        self.password_cooldown_seconds = password_cooldown_seconds
        self.sms_cooldown_seconds = sms_cooldown_seconds

    def load_jar(self) -> http.cookiejar.MozillaCookieJar:
        jar = http.cookiejar.MozillaCookieJar(str(self.paths.cas_jar))
        if self.paths.cas_jar.is_file():
            try:
                jar.load(ignore_discard=True, ignore_expires=True)
            except Exception:
                pass
        return jar

    def save_jar(self, jar: http.cookiejar.MozillaCookieJar) -> None:
        ensure_config_dir(self.paths.root)
        tmp = self.paths.root / f".cas-jar-{os.getpid()}-{time.time_ns()}.tmp"
        try:
            jar.save(str(tmp), ignore_discard=True, ignore_expires=True)
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.paths.cas_jar)
        finally:
            if tmp.exists():
                try:
                    tmp.unlink()
                except OSError:
                    pass

    @staticmethod
    def find_tgc(jar: http.cookiejar.CookieJar) -> Optional[http.cookiejar.Cookie]:
        now = time.time()
        for c in jar:
            if c.name in TGC_COOKIE_NAMES and "njfu.edu.cn" in (c.domain or ""):
                if c.expires is None or c.expires > now + 120:
                    return c
        return None

    @staticmethod
    def has_domain_cookie(jar: http.cookiejar.CookieJar, domain_substr: str) -> bool:
        now = time.time()
        for c in jar:
            if domain_substr in (c.domain or ""):
                if c.expires is None or c.expires > now + 30:
                    return True
        return False

    def jar_mtime(self) -> float:
        try:
            return self.paths.cas_jar.stat().st_mtime
        except OSError:
            return 0.0

    def _check_breaker(self, cred_hash: str, *, force: bool = False) -> None:
        state = load_auth_state(self.paths)
        if not state.get("tripped"):
            return
        if state.get("credentialHash") and state.get("credentialHash") != cred_hash:
            self._clear_breaker(cred_hash)
            return
        if force:
            return
        reason = state.get("trippedReason") or state.get("trippedKind") or "上次登录失败"
        raise CircuitOpenError(
            f"防锁号熔断中：{reason}",
            system="uia",
            detail=f"trippedAt={state.get('trippedAt')}, kind={state.get('trippedKind')}",
        )

    def _trip_breaker(self, cred_hash: str, err: NjfuError) -> None:
        state = load_auth_state(self.paths)
        state.update(
            {
                "tripped": True,
                "trippedKind": err.kind,
                "trippedReason": err.message,
                "trippedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                "credentialHash": cred_hash,
                "consecutiveFailures": int(state.get("consecutiveFailures") or 0) + 1,
            }
        )
        save_auth_state(state, self.paths)

    def _clear_breaker(self, cred_hash: str, *, mark_login: bool = False) -> None:
        state = load_auth_state(self.paths)
        now_iso = time.strftime("%Y-%m-%dT%H:%M:%S%z")
        state.update(
            {
                "tripped": False,
                "trippedKind": None,
                "trippedReason": None,
                "trippedAt": None,
                "credentialHash": cred_hash,
                "consecutiveFailures": 0,
                "lastSuccessAt": now_iso,
            }
        )
        if mark_login:
            state["lastLoginAt"] = now_iso
        save_auth_state(state, self.paths)

    def _resolve_rsa_key(self, opener: urllib.request.OpenerDirector) -> tuple[str, str]:
        if os.environ.get("NJFU_DYNAMIC_RSA_KEY") == "1":
            try:
                res = fetch_url(opener, self.login_js_url, timeout=10, system="uia", check_maintenance=False)
                pair = extract_keypair_from_js(res.text)
                if pair:
                    return pair
            except Exception:
                pass
        return DEFAULT_EXPONENT_HEX, DEFAULT_MODULUS_HEX

    def _enforce_cooldown(self, field: str, cooldown_seconds: float, label: str) -> None:
        if cooldown_seconds <= 0:
            return
        state = load_auth_state(self.paths)
        last_ts = float(state.get(field) or 0.0)
        elapsed = time.time() - last_ts
        if last_ts > 0 and elapsed < cooldown_seconds:
            remain = max(1, int(cooldown_seconds - elapsed + 0.99))
            raise RateLimitedError(f"{label}冷却中，请 {remain} 秒后再试", system="uia")

    def _mark_attempt_ts(self, field: str) -> None:
        state = load_auth_state(self.paths)
        state[field] = time.time()
        save_auth_state(state, self.paths)

    def _submit_password_step(
        self,
        student_no: str,
        password: str,
        cred_hash: str,
        jar: http.cookiejar.MozillaCookieJar,
        service: str,
    ) -> tuple[http.cookiejar.MozillaCookieJar, urllib.request.OpenerDirector, str, HttpResponse]:
        self._enforce_cooldown("lastPasswordAttemptTs", self.password_cooldown_seconds, "密码登录")
        self._mark_attempt_ts("lastPasswordAttemptTs")

        fresh_jar = http.cookiejar.MozillaCookieJar()
        _copy_trusted_cookies(jar, fresh_jar)
        if not any(c.name == "CAS_FP" for c in fresh_jar):
            fresh_jar.set_cookie(_build_stable_cas_fp(self.paths))

        op = self._opener_factory(fresh_jar, follow_redirects=False)
        login_url = f"{self.login_url}?service={urllib.parse.quote(service, safe='')}"

        get_res = fetch_url(op, login_url, timeout=LOGIN_TIMEOUT, system="uia", allow_redirect_codes=True)
        if get_res.status >= 400:
            raise SchemaChangedError(f"登录页返回异常 HTTP {get_res.status}", http_status=get_res.status, system="uia")
        page_html = get_res.text

        if _ACTIVE_OTP_INPUT_RE.search(page_html):
            err = ChallengeRequiredError("页面要求输入动态验证码（otpauthcode）", system="uia")
            self._trip_breaker(cred_hash, err)
            raise err

        execution = _extract_execution(page_html)
        if not execution:
            raise SchemaChangedError("登录页缺少 execution 字段", system="uia", detail=page_html[:300])

        exp_hex, mod_hex = self._resolve_rsa_key(op)
        encrypted_pwd = encrypt_password(password, exp_hex, mod_hex)
        form_body = urllib.parse.urlencode(
            {
                "username": student_no,
                "password": encrypted_pwd,
                "execution": execution,
                "encrypted": "true",
                "_eventId": "submit",
                "loginType": "1",
                "rememberMe": "true",
            }
        ).encode("utf-8")

        post_req = urllib.request.Request(
            login_url,
            data=form_body,
            headers={
                "Content-Type": "application/x-www-form-urlencoded",
                "Origin": UIA_ORIGIN,
                "Referer": login_url,
            },
            method="POST",
        )
        post_res = fetch_url(op, post_req, timeout=LOGIN_TIMEOUT, system="uia", allow_redirect_codes=True)
        return fresh_jar, op, login_url, post_res

    def _submit_device_trust(
        self,
        op: urllib.request.OpenerDirector,
        login_url: str,
        page_html: str,
        *,
        trust_device: bool = True,
    ) -> tuple[HttpResponse, str]:
        execution = _extract_execution(page_html)
        if not execution:
            raise SchemaChangedError("新设备信任确认页缺少 execution 字段", system="uia")
        event_id = "trustDevice" if trust_device else "trustOnce"
        body = urllib.parse.urlencode({"execution": execution, "_eventId": event_id}).encode("utf-8")
        req = urllib.request.Request(
            login_url,
            data=body,
            headers={
                "Content-Type": "application/x-www-form-urlencoded",
                "Origin": UIA_ORIGIN,
                "Referer": login_url,
            },
            method="POST",
        )
        res = fetch_url(op, req, timeout=LOGIN_TIMEOUT, system="uia", allow_redirect_codes=True)
        return res, res.headers.get("location", "")

    def _finalize_login(
        self,
        fresh_jar: http.cookiejar.MozillaCookieJar,
        jar: http.cookiejar.MozillaCookieJar,
        cred_hash: str,
        location: str,
    ) -> dict[str, object]:
        tgc = self.find_tgc(fresh_jar)
        # Do not merge an expired CAS or path-specific /jsxsd session into a fresh
        # sign-in. Cookies with a different Path would otherwise co-exist by name.
        for c in list(jar):
            domain = c.domain.lstrip(".").lower()
            if domain == "jwxt.njfu.edu.cn" or (
                    domain in ("uia.njfu.edu.cn","njfu.edu.cn") and c.name in _EPHEMERAL_CAS_COOKIES):
                jar.clear(c.domain,c.path,c.name)
        for c in fresh_jar:
            if c.domain.lstrip(".").lower() != "jwxt.njfu.edu.cn":
                jar.set_cookie(c)
        self.save_jar(jar)
        self._clear_breaker(cred_hash, mark_login=True)
        self._clear_pending_2fa()
        days = 0
        if tgc and tgc.expires:
            days = max(0, round((tgc.expires - time.time()) / 86400))
        return {
            "ok": True,
            "source": "uia",
            "status": "ok",
            "tgcCookie": tgc.name if tgc else None,
            "expiresInDays": days,
            "trustedDevice": any(c.name == "CAS_DEVICE" for c in jar),
            "fetchedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        }

    def _clear_pending_2fa(self) -> None:
        try:
            if self.paths.pending_2fa.exists():
                self.paths.pending_2fa.unlink()
        except OSError:
            pass

    def _cas_password_login(
        self,
        student_no: str,
        password: str,
        cred_hash: str,
        jar: http.cookiejar.MozillaCookieJar,
        service: str = EHALL_SERVICE,
    ) -> dict[str, object]:
        fresh_jar, op, login_url, post_res = self._submit_password_step(student_no, password, cred_hash, jar, service)
        location = post_res.headers.get("location", "")

        # Android 仅信任本次登录。
        if (
            self.find_tgc(fresh_jar) is None
            and not ("ticket=" in location and post_res.status in (301, 302, 303))
            and not _DOUBLE_SUBMIT_RE.search(post_res.text)
            and _DEVICE_TRUST_RE.search(post_res.text)
        ):
            post_res, location = self._submit_device_trust(op, login_url, post_res.text, trust_device=False)

        if self.find_tgc(fresh_jar) is not None or ("ticket=" in location and post_res.status in (301, 302, 303)):
            return self._finalize_login(fresh_jar, jar, cred_hash, location)

        err = self._classify_login_failure(post_res, location)
        if err.trips_breaker:
            self._trip_breaker(cred_hash, err)
        raise err

    def _classify_login_failure(self, res: HttpResponse, location: str) -> NjfuError:
        body = res.text
        msgs = _extract_error_messages(body)
        body_clean = re.sub(r"(?is)<(head|style)[^>]*>.*?</\1>", " ", body)
        combined = f"{msgs}\n{location}\n{body_clean}"

        if _LOCKED_PAT.search(combined):
            return ChallengeRequiredError(
                f"账号可能被锁定或尝试过多：{msgs or '请先在浏览器核对'}",
                http_status=res.status,
                system="uia",
                detail=msgs or location,
            )
        if _DOUBLE_SUBMIT_RE.search(body):
            phone = _extract_input_value(body, "phone")
            tip = f"（{phone}）" if phone else ""
            return ChallengeRequiredError(
                f"新设备需短信双因子校验{tip}",
                hint="调用 njfu_login_begin 发短信验证码，再用 njfu_login_verify(code) 完成一次性可信设备绑定。",
                http_status=res.status,
                system="uia",
                detail=msgs or "doubleSubmit",
            )
        if _DEVICE_TRUST_RE.search(body):
            return ChallengeRequiredError(
                "需完成新设备信任确认",
                hint="调用 njfu_login_begin 完成设备信任绑定。",
                http_status=res.status,
                system="uia",
                detail=msgs or "deviceTrust",
            )
        if _CHALLENGE_PAT.search(combined) or "checkactiveact" in location.lower():
            return ChallengeRequiredError(
                f"触发额外安全校验：{msgs or location or '需人工确认'}",
                http_status=res.status,
                system="uia",
                detail=msgs or location,
            )
        if _CRED_ERR_PAT.search(combined) or res.status == 401:
            return CredentialInvalidError(
                f"认证拒绝：{msgs or '学号或密码错误'}",
                http_status=res.status,
                system="uia",
                detail=msgs,
            )
        return SchemaChangedError(
            f"认证未返回会话 Cookie（HTTP {res.status}）：{msgs or '未知页面'}",
            http_status=res.status,
            system="uia",
            detail=(msgs or location or _strip_tags(body_clean)[:400]),
        )

    def login_begin(
        self,
        *,
        student_no: Optional[str] = None,
        password: Optional[str] = None,
        service: str = JWXT_SERVICE,
        send_sms: bool = True,
    ) -> dict[str, Any]:
        """第一步：用账号密码登录；若需短信双因子，直接发短信（/smsLogin/sendSms_double）并挂起 2FA 会话。"""
        if student_no and password:
            save_credential(student_no, password, self.paths)
        elif student_no or password:
            raise InvalidArgumentError("studentNo 和 password 需要同时提供，或都不传以使用已保存的本机凭据")

        user, pwd, cred_hash = load_credential(self.paths)
        with auth_file_lock(self.paths):
            jar = self.load_jar()
            fresh_jar, op, login_url, res = self._submit_password_step(user, pwd, cred_hash, jar, service)
            location = res.headers.get("location", "")

            # Android 仅信任本次登录。
            if (
                self.find_tgc(fresh_jar) is None
                and not ("ticket=" in location and res.status in (301, 302, 303))
                and not _DOUBLE_SUBMIT_RE.search(res.text)
                and _DEVICE_TRUST_RE.search(res.text)
            ):
                res, location = self._submit_device_trust(op, login_url, res.text, trust_device=False)

            if self.find_tgc(fresh_jar) is not None or ("ticket=" in location and res.status in (301, 302, 303)):
                info = self._finalize_login(fresh_jar, jar, cred_hash, location)
                sso = self._exchange_service_ticket_locked(jar, service, system="sso", issued=location)
                return {**info, "sso": sso}

            # 新设备触发双因子短信
            if _DOUBLE_SUBMIT_RE.search(res.text):
                phone = _extract_input_value(res.text, "phone")
                execution = _extract_execution(res.text)
                if not execution:
                    raise SchemaChangedError("双因子页面缺少 execution 字段", system="uia")
                req_user = _extract_input_value(res.text, "username") or user
                login_type = _extract_input_value(res.text, "loginType") or "2"
                type_val = _extract_input_value(res.text, "type") or "1"

                sms_sent = False
                if send_sms:
                    self._enforce_cooldown("lastSmsSentTs", self.sms_cooldown_seconds, "发送短信验证码")
                    sms_req = urllib.request.Request(
                        self.double_sms_url,
                        data=urllib.parse.urlencode({"request_username": req_user, "type": type_val}).encode("utf-8"),
                        headers={
                            "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
                            "X-Requested-With": "XMLHttpRequest",
                            "Accept": "application/json, text/javascript, */*; q=0.01",
                            "Origin": UIA_ORIGIN,
                            "Referer": login_url,
                        },
                        method="POST",
                    )
                    sms_res = fetch_url(op, sms_req, timeout=LOGIN_TIMEOUT, system="uia", check_maintenance=False)
                    try:
                        parsed = json.loads(sms_res.text)
                    except json.JSONDecodeError as e:
                        raise SchemaChangedError(
                            f"发送短信接口未返回 JSON（HTTP {sms_res.status}）",
                            http_status=sms_res.status,
                            system="uia",
                            detail=sms_res.text[:300],
                        ) from e
                    if not isinstance(parsed, dict) or parsed.get("success") is not True:
                        msg = (
                            (parsed.get("errormsg") or parsed.get("message") or parsed.get("msg"))
                            if isinstance(parsed, dict)
                            else str(parsed)
                        )
                        raise ChallengeRequiredError(
                            f"发送短信验证码失败：{msg or '服务端拒绝'}",
                            hint="稍后再调 njfu_login_begin。",
                            system="uia",
                            detail=str(parsed)[:300],
                        )
                    self._mark_attempt_ts("lastSmsSentTs")
                    sms_sent = True

                # 暂存挂起的 2FA 会话（含 SESSION 与 CAS_FP，权限 0600）
                atomic_write_json(
                    self.paths.pending_2fa,
                    {
                        "createdAt": time.time(),
                        "expiresAt": time.time() + PENDING_2FA_TTL_SECONDS,
                        "service": service,
                        "loginUrl": login_url,
                        "username": req_user,
                        "phone": phone,
                        "execution": execution,
                        "loginType": login_type,
                        "type": type_val,
                        "credHash": cred_hash,
                        "cookies": _serialize_jar_cookies(fresh_jar),
                    },
                    mode=0o600,
                )
                return {
                    "ok": True,
                    "source": "uia",
                    "status": "sms_sent" if sms_sent else "need_sms",
                    "phone": phone,
                    "expiresInSeconds": PENDING_2FA_TTL_SECONDS,
                    "next": "把短信验证码传给 njfu_login_verify(code)。",
                    "fetchedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                }

            err = self._classify_login_failure(res, location)
            if err.trips_breaker:
                self._trip_breaker(cred_hash, err)
            raise err

    def login_verify(self, code: str, *, trust_device: bool = True) -> dict[str, Any]:
        """第二步：提交短信验证码并自动设为可信任设备，持久化全部 Cookie。"""
        sms_code = (code or "").strip()
        if not sms_code:
            raise InvalidArgumentError("短信验证码不能为空")

        with auth_file_lock(self.paths):
            pending = load_json_safe(self.paths.pending_2fa, default=None)
            if not isinstance(pending, dict) or not pending.get("execution"):
                raise AuthExpiredError("没有进行中的短信验证会话，请先调用 njfu_login_begin", system="uia")
            if time.time() > float(pending.get("expiresAt") or 0):
                self._clear_pending_2fa()
                raise AuthExpiredError("短信验证会话已过期，请重新调用 njfu_login_begin", system="uia")

            fresh_jar = http.cookiejar.MozillaCookieJar()
            _restore_jar_cookies(pending.get("cookies") or [], fresh_jar)
            op = self._opener_factory(fresh_jar, follow_redirects=False)
            login_url = str(pending["loginUrl"])
            service = str(pending.get("service") or JWXT_SERVICE)
            cred_hash = str(pending.get("credHash") or "")

            submit_body = urllib.parse.urlencode(
                {
                    "phone": str(pending.get("phone") or ""),
                    "username": str(pending.get("username") or ""),
                    "smsCode": sms_code,
                    "execution": str(pending["execution"]),
                    "_eventId": "doubleSubmit",
                    "loginType": str(pending.get("loginType") or "2"),
                    "type": str(pending.get("type") or "1"),
                }
            ).encode("utf-8")
            req = urllib.request.Request(
                login_url,
                data=submit_body,
                headers={
                    "Content-Type": "application/x-www-form-urlencoded",
                    "Origin": UIA_ORIGIN,
                    "Referer": login_url,
                },
                method="POST",
            )
            res = fetch_url(op, req, timeout=LOGIN_TIMEOUT, system="uia", allow_redirect_codes=True)
            location = res.headers.get("location", "")

            # 如果紧接着弹出“新设备信任”页，自动提交 trustDevice
            if self.find_tgc(fresh_jar) is None and not ("ticket=" in location and res.status in (301, 302, 303)):
                if _DEVICE_TRUST_RE.search(res.text):
                    res, location = self._submit_device_trust(op, login_url, res.text, trust_device=trust_device)

            if self.find_tgc(fresh_jar) is not None or ("ticket=" in location and res.status in (301, 302, 303)):
                jar = self.load_jar()
                info = self._finalize_login(fresh_jar, jar, cred_hash, location)
                sso = self._exchange_service_ticket_locked(jar, service, system="sso", issued=location)
                return {**info, "trustedDevice": trust_device, "sso": sso}

            # 验证码填错时更新新下发的 execution 方便用户重试一次，不删会话
            new_exec = _extract_execution(res.text)
            if new_exec and _DOUBLE_SUBMIT_RE.search(res.text):
                pending["execution"] = new_exec
                pending["cookies"] = _serialize_jar_cookies(fresh_jar)
                atomic_write_json(self.paths.pending_2fa, pending, mode=0o600)
                msgs = _extract_error_messages(res.text)
                raise ChallengeRequiredError(
                    f"短信验证码校验未通过：{msgs or '验证码错误或已过期'}",
                    hint="核对验证码后再调 njfu_login_verify，或重新调 njfu_login_begin。",
                    http_status=res.status,
                    system="uia",
                    trips_breaker=False,
                )

            self._clear_pending_2fa()
            raise self._classify_login_failure(res, location)

    def interactive_login(
        self,
        *,
        service: str = JWXT_SERVICE,
        prompt_fn: Callable[[str], str] = input,
        getpass_fn: Callable[[str], str] = getpass.getpass,
        print_fn: Callable[[str], None] = print,
    ) -> dict[str, Any]:
        """终端一步登录：若本机无凭据先安全录入，随后自动发短信并设为可信设备。"""
        student_no: Optional[str] = None
        password: Optional[str] = None
        if not self.paths.credential.is_file():
            student_no = prompt_fn("请输入南林学号/工号：").strip()
            password = getpass_fn("请输入统一身份认证密码（输入不回显）：")
            if not student_no or not password:
                raise InvalidArgumentError("学号和密码均不能为空")
        res = self.login_begin(student_no=student_no, password=password, service=service, send_sms=True)
        if res.get("status") == "ok":
            return res
        print_fn(f"已向 {res.get('phone') or '绑定手机'} 发送短信验证码。")
        code = prompt_fn("输入验证码：").strip()
        return self.login_verify(code, trust_device=True)

    def refresh_login(
        self,
        *,
        force: bool = False,
        service: str = JWXT_SERVICE,
    ) -> dict[str, object]:
        if self.paths.interactive_login_only:
            with auth_file_lock(self.paths):
                jar = self.load_jar()
                if force or self.find_tgc(jar) is None:
                    raise AuthExpiredError("请在账号页重新验证", system="sso")
                return {"ok": True, "sso": self._exchange_service_ticket_locked(jar, service, system="sso")}
        student_no, password, cred_hash = load_credential(self.paths)
        with auth_file_lock(self.paths):
            self._check_breaker(cred_hash, force=force)
            jar = self.load_jar()
            login_info: dict[str, object]
            if force or self.find_tgc(jar) is None:
                login_info = self._cas_password_login(student_no, password, cred_hash, jar, service=service)
            else:
                login_info = {
                    "ok": True,
                    "source": "uia",
                    "status": "ok",
                    "reusedTgc": True,
                    "trustedDevice": any(c.name == "CAS_DEVICE" for c in jar),
                    "fetchedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                }
            sso_info = self._exchange_service_ticket_locked(jar, service, system="sso")
            return {**login_info, "sso": sso_info}

    def _exchange_service_ticket_locked(
        self,
        jar: http.cookiejar.MozillaCookieJar,
        service_url: str,
        *,
        system: str,
        issued: str = "",
    ) -> dict[str, object]:
        # 南林强智教务（jwxt.njfu.edu.cn）需先访问入口种下 bzb_njw + SERVERID，
        # 否则直接带 CAS ticket 落地会触发后端 Tomcat 500。
        is_jwxt = urllib.parse.urlsplit(service_url).hostname == "jwxt.njfu.edu.cn"
        if is_jwxt and not self.has_domain_cookie(jar,"jwxt.njfu.edu.cn"):
            op_pre = self._opener_factory(jar, follow_redirects=False)
            try:
                fetch_url(
                    op_pre,
                    "https://jwxt.njfu.edu.cn/",
                    timeout=LOGIN_TIMEOUT,
                    system="jwxt",
                    allow_redirect_codes=True,
                    check_maintenance=False,
                )
            except Exception:
                pass

        # Interactive sign-in may issue only a one-use service ticket, with no
        # persistent TGC. Use it for its exact target instead of asking CAS twice.
        target = urllib.parse.urlsplit(service_url)
        callback = urllib.parse.urlsplit(issued)
        if (is_jwxt and self.find_tgc(jar) is None and callback.scheme in ("http","https") and callback.netloc == target.netloc
                and (callback.path or "/") == (target.path or "/") and not callback.fragment
                and not target.query and re.fullmatch(r"ticket=[A-Za-z0-9._~%-]+",callback.query)):
            loc = issued
        else:
            cas_url = f"{self.login_url}?service={urllib.parse.quote(service_url, safe='')}"
            op_nr = self._opener_factory(jar, follow_redirects=False)
            res = fetch_url(op_nr, cas_url, timeout=LOGIN_TIMEOUT, system="uia", allow_redirect_codes=True)
            loc = res.headers.get("location", "")
            if res.status not in (301, 302, 303) or "ticket=" not in loc:
                if res.status == 403:
                    raise NjfuError("认证服务拒绝当前访问",kind="access_denied",system="uia")
                raise AuthExpiredError("CAS 未签发 Service Ticket（TGC 已过期或无效）", system="uia")

        op_follow = self._opener_factory(jar, follow_redirects=True)
        svc_res = fetch_url(op_follow, loc, timeout=LOGIN_TIMEOUT, system=system)
        landed = urllib.parse.urlsplit(svc_res.url)
        # Do not navigate to another student homepage after CAS. A landing
        # route can return 404/405 after setting the service cookie. As upstream,
        # let the requested read tool determine whether the session actually works.
        self.save_jar(jar)
        if (landed.hostname == "uia.njfu.edu.cn" and landed.path.rstrip("/") == "/authserver/login") or svc_res.status == 401:
            if is_jwxt and self.paths.interactive_login_only:
                raise NjfuError("教务没有接受已签发的票据",kind="jwxt_session",system="jwxt")
            raise AuthExpiredError("目标系统未接受票据并跳回统一认证", system=system)
        if is_jwxt and svc_res.status >= 400 and not (
                svc_res.status in (400,404,405) and landed.hostname == "jwxt.njfu.edu.cn"
                and self.has_domain_cookie(jar,"jwxt.njfu.edu.cn")):
            raise NjfuError("教务入口未能打开",kind="access_denied" if svc_res.status==403 else "jwxt_entry",
                            system="jwxt",http_status=svc_res.status)
        return {
            "service": service_url,
            "finalUrl": svc_res.url,
            "status": svc_res.status,
            "bytes": len(svc_res.body),
        }

    def ensure_service_session(
        self,
        service_url: str,
        *,
        system: str,
        previous_jar_mtime: float = 0.0,
        force_relogin: bool = False,
    ) -> http.cookiejar.MozillaCookieJar:
        with auth_file_lock(self.paths):
            if not force_relogin and previous_jar_mtime > 0 and self.jar_mtime() > previous_jar_mtime + 0.01:
                return self.load_jar()

            jar = self.load_jar()

            if not force_relogin and self.find_tgc(jar) is not None:
                try:
                    self._exchange_service_ticket_locked(jar, service_url, system=system)
                    return jar
                except AuthExpiredError:
                    pass

            # A campus query may reuse an active school session, but on Android only the explicit
            # login UI is allowed to submit a password or start another verification challenge.
            if self.paths.interactive_login_only:
                raise AuthExpiredError("校园会话需要本人重新验证", system=system)
            student_no, password, cred_hash = load_credential(self.paths)
            self._check_breaker(cred_hash, force=False)
            self._cas_password_login(student_no, password, cred_hash, jar, service=service_url)
            self._exchange_service_ticket_locked(jar, service_url, system=system)
            return jar

    def run_authenticated(
        self,
        *,
        service_url: str,
        system: str,
        action: Callable[[http.cookiejar.MozillaCookieJar], object],
        domain_hint: Optional[str] = None,
    ) -> object:
        jar = self.load_jar()
        before_mtime = self.jar_mtime()

        def read_session(current):
            if not self.paths.interactive_login_only or system != "jwxt":
                return action(current)
            # Every Android tool call opens a new adapter. Persist a rotated session
            # after a successful query, never over a newer login or a logout.
            def state():
                return [(c.domain,c.path,c.name,c.value,c.expires,c.secure) for c in current]
            before = state()
            stamp = self.jar_mtime()
            result = action(current)
            if state() != before and stamp > 0:
                with auth_file_lock(self.paths):
                    if self.jar_mtime() == stamp:
                        self.save_jar(current)
            return result

        if domain_hint is None or self.has_domain_cookie(jar, domain_hint):
            try:
                return read_session(jar)
            except AuthExpiredError:
                if getattr(self, "single_attempt", False):
                    raise

        jar = self.ensure_service_session(
            service_url,
            system=system,
            previous_jar_mtime=before_mtime,
            force_relogin=False,
        )
        try:
            return read_session(jar)
        except AuthExpiredError:
            if self.paths.interactive_login_only:
                if system == "jwxt" and self.find_tgc(jar) is not None and domain_hint == "jwxt.njfu.edu.cn":
                    raise NjfuError("教务未接受新会话",kind="jwxt_session",system="jwxt") from None
                raise
            jar = self.ensure_service_session(
                service_url,
                system=system,
                previous_jar_mtime=0.0,
                force_relogin=True,
            )
            return action(jar)
