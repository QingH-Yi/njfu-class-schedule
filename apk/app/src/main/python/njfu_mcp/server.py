"""MCP JSON-RPC 2.0 协议层（STDIO 传输与通用消息分发）。"""

from __future__ import annotations

import json
import signal
import sys
from typing import Any, IO, Optional

from . import SERVER_NAME, SERVER_TITLE, __version__
from .adapters.ehall import EhallAdapter
from .adapters.jwxt import JwxtAdapter
from .auth import UiaAuthManager
from .config import ConfigPaths
from .errors import NjfuError, redact_secrets
from .service import CampusService, TOOL_BY_NAME, TOOLS

SUPPORTED_PROTOCOLS = ("2025-06-18", "2025-03-26", "2024-11-05")

INSTRUCTIONS = (
    "南京林业大学 MCP（教务查询、一卡通余额与账单、通知公告、智慧学工请假全流程、图书借阅、淮安羽毛球预约、白马班车预约）。"
    "排障先调 njfu_status。首次或换设备需短信时，调 njfu_login_begin 发短信再用 njfu_login_verify(code) 自动信任本机。"
    "请假、销假、续借、场馆与班车预约等写操作默认 dryRun=true 先核对不提交，待用户确认后再传 dryRun=false 执行；回复用户时请用自然口语，勿提及 dryRun/预演/校验等内部术语。"
    "遇 credential_invalid/circuit_open/maintenance 勿重试；rate_limited 稍后再试。"
)


class NjfuMcpServer:
    """无外部依赖的 MCP JSON-RPC 2.0 stdio 服务端。"""

    def __init__(
        self,
        *,
        service: Optional[CampusService] = None,
        paths: Optional[ConfigPaths] = None,
        auth: Optional[UiaAuthManager] = None,
        jwxt: Optional[JwxtAdapter] = None,
        ehall: Optional[EhallAdapter] = None,
    ) -> None:
        self.service = service or CampusService(paths=paths, auth=auth, jwxt=jwxt, ehall=ehall)

    def call_tool(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        return self.service.call(name, args)

    def handle_message(self, msg: Any) -> Optional[dict[str, Any]]:
        if not isinstance(msg, dict):
            return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Invalid Request"}}

        req_id = msg.get("id")
        has_id = "id" in msg and req_id is not None
        method = msg.get("method")
        params = msg.get("params") or {}

        if not isinstance(method, str):
            if "result" in msg or "error" in msg:
                return None
            return {
                "jsonrpc": "2.0",
                "id": req_id if has_id else None,
                "error": {"code": -32600, "message": "Invalid Request: missing method"},
            }

        if method == "initialize":
            asked = params.get("protocolVersion") if isinstance(params, dict) else None
            proto = asked if asked in SUPPORTED_PROTOCOLS else SUPPORTED_PROTOCOLS[0]
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": proto,
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {"name": SERVER_NAME, "title": SERVER_TITLE, "version": __version__},
                    "instructions": INSTRUCTIONS,
                },
            }

        if method.startswith("notifications/"):
            return None

        if method == "ping":
            return {"jsonrpc": "2.0", "id": req_id, "result": {}}

        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}

        if method == "tools/call":
            if not isinstance(params, dict) or not isinstance(params.get("name"), str):
                return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": "Invalid params: name must be string"}}
            name = params["name"]
            if name not in TOOL_BY_NAME:
                return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32602, "message": f"Unknown tool: {name}"}}
            try:
                payload = self.service.call(name, params.get("arguments"))
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False, indent=1)}],
                        "isError": False,
                    },
                }
            except NjfuError as e:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(e.to_dict(tool=name), ensure_ascii=False, indent=1)}],
                        "isError": True,
                    },
                }
            except Exception as e:
                err_payload = {
                    "ok": False,
                    "error": {
                        "kind": "internal_error",
                        "message": redact_secrets(f"{type(e).__name__}: {e}"),
                        "retryable": False,
                        "tool": name,
                    },
                }
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps(err_payload, ensure_ascii=False, indent=1)}],
                        "isError": True,
                    },
                }

        if has_id:
            return {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}}
        return None

    @staticmethod
    def _write_json(stdout: IO[str], payload: dict[str, Any]) -> bool:
        try:
            stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
            stdout.flush()
            return True
        except BrokenPipeError:
            return False

    def serve_stdio(self, stdin: IO[str] = sys.stdin, stdout: IO[str] = sys.stdout) -> int:
        stop = False

        def _on_signal(_signum: int, _frame: Any) -> None:
            nonlocal stop
            stop = True

        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                signal.signal(sig, _on_signal)
            except (ValueError, OSError):
                pass

        for line in stdin:
            if stop:
                break
            raw = line.strip()
            if not raw:
                continue
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                if not self._write_json(
                    stdout, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}}
                ):
                    return 0
                continue
            resp = self.handle_message(msg)
            if resp is not None:
                if not self._write_json(stdout, resp):
                    return 0
        return 0
