"""本机配置、凭据（0600 原子写入）、会话文件与跨进程并发锁管理。"""

from __future__ import annotations

from contextlib import contextmanager
from dataclasses import dataclass, field
import hashlib
import json
import os
from pathlib import Path
import tempfile
import time
from typing import Any, Iterator, Optional

try:
    import fcntl as _fcntl
except ImportError:  # Windows
    _fcntl = None

try:
    import msvcrt as _msvcrt
except ImportError:  # POSIX
    _msvcrt = None

from .errors import MissingCredentialError, NjfuError

DEFAULT_CONFIG_DIR_NAME = ".config/njfu"

STATUS_SPECS = (
    ("credential.json", "credential", True, "缺失：传账号密码调 njfu_login_begin，或运行 njfu-mcp --login"),
    ("cas-jar.txt", "session", True, "缺失：首次登录自动创建"),
    ("auth-state.json", "state", True, None),
    ("config.json", "config", False, None),
)


@dataclass(frozen=True)
class ConfigPaths:
    root: Path
    credential: Path
    cas_jar: Path
    auth_state: Path
    pending_2fa: Path
    config: Path
    lock_file: Path
    # Android passes credentials for this invocation only.
    mobile_login: Optional[tuple[str, str]] = field(default=None, repr=False)
    interactive_login_only: bool = False


def get_config_dir(override: Optional[str | Path] = None) -> Path:
    if override is not None:
        return Path(override).expanduser().resolve()
    env_dir = os.environ.get("NJFU_CONFIG_DIR", "").strip()
    if env_dir:
        return Path(env_dir).expanduser().resolve()
    return (Path.home() / DEFAULT_CONFIG_DIR_NAME).resolve()


def get_paths(config_dir: Optional[str | Path] = None) -> ConfigPaths:
    root = get_config_dir(config_dir)
    return ConfigPaths(
        root=root,
        credential=root / "credential.json",
        cas_jar=root / "cas-jar.txt",
        auth_state=root / "auth-state.json",
        pending_2fa=root / "pending-2fa.json",
        config=root / "config.json",
        lock_file=root / "auth.lock",
    )


def ensure_config_dir(root: Path) -> None:
    root.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(root, 0o700)
    except OSError:
        pass


def atomic_write_text(path: Path, content: str, mode: int = 0o600) -> None:
    ensure_config_dir(path.parent)
    fd, tmp_name = tempfile.mkstemp(prefix=".tmp-", dir=str(path.parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp_path, mode)
        os.replace(tmp_path, path)
    except Exception:
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except OSError:
            pass
        raise


def atomic_write_json(path: Path, data: Any, mode: int = 0o600) -> None:
    atomic_write_text(path, json.dumps(data, ensure_ascii=False, indent=2) + "\n", mode=mode)


def load_json_safe(path: Path, default: Any = None) -> Any:
    if not path.is_file():
        return {} if default is None else default
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return {} if default is None else default


def credential_fingerprint(student_no: str, password: str) -> str:
    """单向指纹，仅用于判断凭据是否被用户更新，绝不反推明文。"""
    h = hashlib.sha256()
    h.update(student_no.encode("utf-8"))
    h.update(b"\x00")
    h.update(password.encode("utf-8"))
    return h.hexdigest()[:24]


def load_credential(paths: Optional[ConfigPaths] = None) -> tuple[str, str, str]:
    if paths and paths.mobile_login:
        user, password = paths.mobile_login
        return user, password, credential_fingerprint(user, password)
    p = (paths or get_paths()).credential
    if not p.is_file():
        raise MissingCredentialError(f"未找到本机凭据文件：{p}")
    try:
        raw = json.loads(p.read_text(encoding="utf-8"))
    except Exception as e:
        raise MissingCredentialError(f"凭据文件 JSON 损坏：{p}", detail=str(e)) from e
    if not isinstance(raw, dict):
        raise MissingCredentialError(f"凭据文件格式错误（应为 JSON 对象）：{p}")
    student_no = str(raw.get("studentNo") or "").strip()
    password = str(raw.get("password") or "")
    if not student_no or not password:
        raise MissingCredentialError(f"凭据文件缺少 studentNo 或 password：{p}")
    return student_no, password, credential_fingerprint(student_no, password)


def save_credential(student_no: str, password: str, paths: Optional[ConfigPaths] = None) -> Path:
    p = paths or get_paths()
    atomic_write_json(
        p.credential,
        {
            "studentNo": student_no.strip(),
            "password": password,
            "updatedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        },
        mode=0o600,
    )
    return p.credential


def load_user_config(paths: Optional[ConfigPaths] = None) -> dict[str, Any]:
    p = paths or get_paths()
    data = load_json_safe(p.config, default={})
    return data if isinstance(data, dict) else {}


def load_auth_state(paths: Optional[ConfigPaths] = None) -> dict[str, Any]:
    p = paths or get_paths()
    data = load_json_safe(p.auth_state, default={})
    return data if isinstance(data, dict) else {}


def save_auth_state(state: dict[str, Any], paths: Optional[ConfigPaths] = None) -> None:
    p = paths or get_paths()
    atomic_write_json(p.auth_state, state, mode=0o600)


def _try_lock_fd(fd: int) -> bool:
    if _fcntl is not None:
        try:
            _fcntl.flock(fd, _fcntl.LOCK_EX | _fcntl.LOCK_NB)
            return True
        except BlockingIOError:
            return False
    if _msvcrt is not None:
        try:
            os.lseek(fd, 0, os.SEEK_SET)
            _msvcrt.locking(fd, _msvcrt.LK_NBLCK, 1)
            return True
        except OSError:
            return False
    return True


def _unlock_fd(fd: int) -> None:
    if _fcntl is not None:
        try:
            _fcntl.flock(fd, _fcntl.LOCK_UN)
        except OSError:
            pass
    elif _msvcrt is not None:
        try:
            os.lseek(fd, 0, os.SEEK_SET)
            _msvcrt.locking(fd, _msvcrt.LK_UNLCK, 1)
        except OSError:
            pass


@contextmanager
def auth_file_lock(paths: Optional[ConfigPaths] = None, timeout_seconds: float = 15.0) -> Iterator[None]:
    """跨平台（macOS / Linux / Windows）排他文件锁，超时返回带持锁 PID 的结构化错误。"""
    p = paths or get_paths()
    ensure_config_dir(p.root)
    fd = os.open(str(p.lock_file), os.O_CREAT | os.O_RDWR, 0o600)
    deadline = time.monotonic() + timeout_seconds
    acquired = False
    try:
        while True:
            if _try_lock_fd(fd):
                acquired = True
                try:
                    os.ftruncate(fd, 0)
                    os.lseek(fd, 0, os.SEEK_SET)
                    os.write(fd, f"{os.getpid()}\n".encode("ascii"))
                except OSError:
                    pass
                break
            if time.monotonic() >= deadline:
                holder = ""
                try:
                    holder = p.lock_file.read_text(encoding="utf-8").strip()
                except OSError:
                    pass
                pid_tip = f"（持锁 PID {holder}）" if holder else ""
                raise NjfuError(
                    f"等待认证锁超时（{timeout_seconds:.0f}s）{pid_tip}",
                    kind="lock_timeout",
                    retryable=True,
                    hint="检查是否有未退出的终端 --login 进程，关闭后重试。",
                    system="uia",
                )
            time.sleep(0.05)
        yield
    finally:
        if acquired:
            try:
                os.ftruncate(fd, 0)
            except OSError:
                pass
            _unlock_fd(fd)
        os.close(fd)


def _human_age(seconds: int) -> str:
    if seconds < 90:
        return f"{seconds} 秒"
    if seconds < 5400:
        return f"{round(seconds / 60)} 分钟"
    if seconds < 172800:
        return f"{round(seconds / 3600)} 小时"
    return f"{round(seconds / 86400)} 天"


def inspect_local_status(paths: Optional[ConfigPaths] = None) -> dict[str, Any]:
    """纯离线只读自检：绝不读取密码或 Cookie 明文。"""
    p = paths or get_paths()
    files: list[dict[str, Any]] = []
    issues: list[str] = []
    hints: list[str] = []

    for name, role, is_secret, advice in STATUS_SPECS:
        fp = p.root / name
        info: dict[str, Any] = {"name": name, "role": role, "exists": False}
        if fp.is_file():
            st = fp.stat()
            mode = st.st_mode & 0o777
            age_sec = max(0, int(time.time() - st.st_mtime))
            perms_ok = True if os.name == "nt" else (((mode & 0o077) == 0) if is_secret else True)
            info.update(
                {
                    "exists": True,
                    "mode": f"{mode:04o}",
                    "permsOk": perms_ok,
                    "sizeBytes": st.st_size,
                    "modified": time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(st.st_mtime)),
                    "ageSeconds": age_sec,
                    "age": _human_age(age_sec),
                }
            )
            if not perms_ok:
                issues.append(f"permissions:{name}")
                hints.append(f"{name} 权限为 {mode:04o}，建议收紧为 0600：chmod 600 {fp}")
        else:
            if role == "credential":
                issues.append(f"missing:{name}")
            if advice:
                hints.append(f"{name} {advice}")
        files.append(info)

    # 读取非密钥的熔断器摘要状态
    state = load_auth_state(p)
    breaker = {
        "tripped": bool(state.get("tripped")),
        "kind": state.get("trippedKind"),
        "reason": state.get("trippedReason"),
        "trippedAt": state.get("trippedAt"),
        "lastLoginAt": state.get("lastLoginAt"),
        "lastSuccessAt": state.get("lastSuccessAt"),
    }
    if breaker["tripped"]:
        issues.append(f"circuit_open:{breaker['kind'] or 'unknown'}")
        hints.append(
            f"防锁号熔断已触发（{breaker['reason'] or breaker['kind']}）。更正凭据后调 njfu_login_begin 或运行 njfu-mcp --login 即可解除。"
        )

    return {
        "ok": len(issues) == 0,
        "configDir": str(p.root),
        "files": files,
        "circuitBreaker": breaker,
        "issues": issues,
        "hints": hints,
        "note": "本检查仅查看文件元数据与熔断器状态，绝不读取任何密码或 Cookie 内容。",
    }
