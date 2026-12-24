"""MCP Streamable HTTP 传输层（/mcp 与 /healthz，支持 Bearer Token 鉴权）。"""

from __future__ import annotations

import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import signal
import sys
from typing import Any, Optional
import uuid

from . import SERVER_NAME, __version__
from .server import NjfuMcpServer

MAX_BODY_BYTES = 1024 * 1024  # 1 MiB 请求体上限，防止恶意大包


def _is_loopback(host: str) -> bool:
    return host in ("127.0.0.1", "localhost", "::1")


def _check_bearer_token(auth_header: str, expected_token: str) -> bool:
    if not expected_token:
        return True
    parts = (auth_header or "").strip().split(" ", 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return False
    return hmac.compare_digest(parts[1].strip(), expected_token)


def build_streamable_http_server(
    mcp_server: NjfuMcpServer,
    *,
    host: str = "127.0.0.1",
    port: int = 8765,
    token: str = "",
    allow_insecure_no_auth: bool = False,
) -> ThreadingHTTPServer:
    """构建支持 MCP Streamable HTTP（/mcp）与健康检查（/healthz）的多线程 HTTP 服务。"""
    if not _is_loopback(host) and not token and not allow_insecure_no_auth:
        raise ValueError(
            f"拒绝无鉴权监听非回环地址 {host}：请设置 --token 或环境变量 NJFU_MCP_TOKEN，避免校园账号暴露给公网。"
        )

    sessions: set[str] = set()

    class McpHttpHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: Any) -> None:
            # 仅向 stderr 输出简洁访问日志（绝不打印 Authorization / 请求体）
            sys.stderr.write(f"[njfu-mcp-http] {self.address_string()} - {format % args}\n")

        def _send_json(
            self,
            status: int,
            payload: Any,
            *,
            extra_headers: Optional[dict[str, str]] = None,
        ) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            for k, v in (extra_headers or {}).items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(body)

        def _send_empty(self, status: int, *, extra_headers: Optional[dict[str, str]] = None) -> None:
            self.send_response(status)
            self.send_header("Content-Length", "0")
            for k, v in (extra_headers or {}).items():
                self.send_header(k, v)
            self.end_headers()

        def _authorized(self) -> bool:
            if _check_bearer_token(self.headers.get("Authorization") or "", token):
                return True
            self._send_json(
                401,
                {"ok": False, "error": "Unauthorized: missing or invalid Bearer token"},
                extra_headers={"WWW-Authenticate": 'Bearer realm="njfu-mcp"'},
            )
            return False

        def do_OPTIONS(self) -> None:  # noqa: N802
            self._send_empty(
                204,
                extra_headers={
                    "Allow": "POST, DELETE, OPTIONS",
                    "Access-Control-Allow-Methods": "POST, DELETE, OPTIONS",
                    "Access-Control-Allow-Headers": "Content-Type, Authorization, Mcp-Session-Id, Accept",
                },
            )

        def do_GET(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0].rstrip("/") or "/"
            if path == "/healthz":
                self._send_json(200, {"ok": True, "server": SERVER_NAME, "version": __version__, "transport": "streamable-http"})
                return
            if path == "/mcp":
                # MCP Streamable HTTP 规范允许不支持服务端主动推送 SSE 的服务器对 GET /mcp 返回 405
                self._send_json(
                    405,
                    {"ok": False, "error": "Method Not Allowed: use POST /mcp for JSON-RPC requests"},
                    extra_headers={"Allow": "POST, DELETE, OPTIONS"},
                )
                return
            self._send_json(404, {"ok": False, "error": "Not Found"})

        def do_DELETE(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0].rstrip("/") or "/"
            if path != "/mcp":
                self._send_json(404, {"ok": False, "error": "Not Found"})
                return
            if not self._authorized():
                return
            sid = (self.headers.get("Mcp-Session-Id") or "").strip()
            if sid:
                sessions.discard(sid)
            self._send_empty(200)

        def do_POST(self) -> None:  # noqa: N802
            path = self.path.split("?", 1)[0].rstrip("/") or "/"
            if path != "/mcp":
                self._send_json(404, {"ok": False, "error": "Not Found"})
                return
            if not self._authorized():
                return

            try:
                content_len = int(self.headers.get("Content-Length") or "0")
            except ValueError:
                self._send_json(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Invalid Content-Length"}})
                return
            if content_len <= 0 or content_len > MAX_BODY_BYTES:
                self._send_json(413, {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Payload empty or too large"}})
                return

            raw = self.rfile.read(content_len)
            try:
                msg = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError):
                self._send_json(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}})
                return

            extra_headers: dict[str, str] = {}
            sid = (self.headers.get("Mcp-Session-Id") or "").strip()

            # 支持单条 JSON-RPC 请求与 JSON-RPC 批处理数组
            if isinstance(msg, list):
                if not msg:
                    self._send_json(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Empty batch"}})
                    return
                responses = []
                for item in msg:
                    resp = mcp_server.handle_message(item)
                    if resp is not None:
                        responses.append(resp)
                    if isinstance(item, dict) and item.get("method") == "initialize" and not sid:
                        sid = uuid.uuid4().hex
                        sessions.add(sid)
                        extra_headers["Mcp-Session-Id"] = sid
                if not responses:
                    self._send_empty(202, extra_headers=extra_headers)
                    return
                self._send_json(200, responses, extra_headers=extra_headers)
                return

            resp = mcp_server.handle_message(msg)
            if isinstance(msg, dict) and msg.get("method") == "initialize":
                sid = uuid.uuid4().hex
                sessions.add(sid)
                extra_headers["Mcp-Session-Id"] = sid
            elif sid:
                extra_headers["Mcp-Session-Id"] = sid

            if resp is None:
                self._send_empty(202, extra_headers=extra_headers)
                return
            self._send_json(200, resp, extra_headers=extra_headers)

    return ThreadingHTTPServer((host, port), McpHttpHandler)


def serve_streamable_http(
    mcp_server: NjfuMcpServer,
    *,
    host: str = "127.0.0.1",
    port: int = 8765,
    token: str = "",
    allow_insecure_no_auth: bool = False,
) -> int:
    httpd = build_streamable_http_server(
        mcp_server,
        host=host,
        port=port,
        token=token,
        allow_insecure_no_auth=allow_insecure_no_auth,
    )

    def _on_signal(_signum: int, _frame: Any) -> None:
        raise KeyboardInterrupt

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(sig, _on_signal)
        except (ValueError, OSError):
            pass

    auth_mode = "Bearer Token 已启用" if token else "无鉴权（仅限本机回环）"
    sys.stderr.write(
        f"[njfu-mcp-http] Streamable HTTP MCP 已启动：http://{host}:{port}/mcp（{auth_mode}）\n"
    )
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
    return 0
