"""统一错误模型与敏感信息脱敏。"""

from __future__ import annotations

import re
from typing import Any, Optional

SECRET_PATTERNS = [
    (re.compile(r'(?i)(password["\']?\s*[:=]\s*["\']?)([^"\'&\s,}]+)'), r"\1***"),
    (
        re.compile(
            r"(?i)((?:CAS)?TGC|CAS_DEVICE|CAS_FP|bzb_njw|bzb_jsxsd|_sop_session_|"
            r"JSESSIONID|MOD_AUTH_CAS|SESSION|jwtOpacAuth|synjones-auth|satoken|jwt|token|cookie)(\s*[:=]\s*)([^;\s,&\"']+)"
        ),
        r"\1\2***",
    ),
    (re.compile(r"\beyJ[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{10,}\b"), "jwt.***"),
    (re.compile(r"\bST-[A-Za-z0-9._-]{8,}\b"), "ST-***"),
    (re.compile(r"\bTGT-[A-Za-z0-9._-]{8,}\b"), "TGT-***"),
    # 18 位身份证号脱敏
    (re.compile(r"(?<!\d)([1-9]\d{2})\d{11}(\d{3}[\dXx])(?!\d)"), r"\1***********\2"),
]


def redact_secrets(text: str, extra_secrets: tuple[str, ...] = ()) -> str:
    """脱敏日志或报错中的密码、Cookie、票据与证件号。"""
    if not text:
        return ""
    out = str(text)
    for secret in extra_secrets:
        if secret and len(secret) >= 3:
            out = out.replace(secret, "***")
    for pat, repl in SECRET_PATTERNS:
        out = pat.sub(repl, out)
    return out


class NjfuError(Exception):
    """所有可控错误的统一基类。"""

    kind: str = "internal_error"
    default_retryable: bool = False
    default_hint: str = ""
    trips_breaker: bool = False

    def __init__(
        self,
        message: str,
        *,
        kind: Optional[str] = None,
        hint: Optional[str] = None,
        retryable: Optional[bool] = None,
        detail: Optional[str] = None,
        http_status: Optional[int] = None,
        system: Optional[str] = None,
        trips_breaker: Optional[bool] = None,
    ) -> None:
        super().__init__(message)
        self.kind = kind or self.kind
        self.message = redact_secrets(message)
        self.hint = hint if hint is not None else self.default_hint
        self.retryable = self.default_retryable if retryable is None else retryable
        self.detail = redact_secrets(detail)[:600] if detail else None
        self.http_status = http_status
        self.system = system
        self.trips_breaker = self.trips_breaker if trips_breaker is None else trips_breaker

    def to_dict(self, tool: Optional[str] = None) -> dict[str, Any]:
        err: dict[str, Any] = {
            "kind": self.kind,
            "message": self.message,
            "retryable": self.retryable,
        }
        if self.hint:
            err["hint"] = self.hint
        if self.system:
            err["source"] = self.system
        if self.http_status is not None:
            err["httpStatus"] = self.http_status
        if self.detail:
            err["detail"] = self.detail
        if tool:
            err["tool"] = tool
        return {"ok": False, "error": err}


class InvalidArgumentError(NjfuError):
    kind = "invalid_argument"
    default_retryable = False
    default_hint = "检查参数格式与范围。"


class MissingCredentialError(NjfuError):
    kind = "missing_credential"
    default_retryable = False
    default_hint = "传 studentNo/password 调 njfu_login_begin，或运行 njfu-mcp --login。"


class CredentialInvalidError(NjfuError):
    kind = "credential_invalid"
    default_retryable = False
    trips_breaker = True
    default_hint = "账号或密码错误，已熔断。更正后重调 njfu_login_begin。"


class ChallengeRequiredError(NjfuError):
    kind = "challenge_required"
    default_retryable = False
    trips_breaker = True
    default_hint = "需短信双因子或人工验证，已熔断。调 njfu_login_begin 发短信后再调 njfu_login_verify。"


class CircuitOpenError(NjfuError):
    kind = "circuit_open"
    default_retryable = False
    default_hint = "防锁号熔断中，禁止重试。更正凭据或调 njfu_login_begin。"


class RateLimitedError(NjfuError):
    kind = "rate_limited"
    default_retryable = True
    default_hint = "操作过快，触发本地限流保护，稍后再试。"


class AuthExpiredError(NjfuError):
    kind = "auth_expired"
    default_retryable = True
    default_hint = "会话过期，调 njfu_refresh_login 续期。"


class MaintenanceError(NjfuError):
    kind = "maintenance"
    default_retryable = False
    default_hint = "学校系统维护中，勿重试。"


class IntranetRequiredError(NjfuError):
    kind = "intranet_required"
    default_retryable = False
    default_hint = "需校园网或 WebVPN。"


class NetworkError(NjfuError):
    kind = "network_error"
    default_retryable = True
    default_hint = "网络超时或中断，稍后重试。"


class SchemaChangedError(NjfuError):
    kind = "schema_changed"
    default_retryable = False
    default_hint = "页面结构变动，未返回空假数据。"
