"""CLI 与 MCP 服务统一入口（STDIO / Streamable HTTP / 终端登录 / 诊断）。"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from typing import Any

from .errors import NjfuError
from .http_server import serve_streamable_http
from .server import NjfuMcpServer
from .service import CampusService


def _run_discover(svc: CampusService) -> int:
    report: dict[str, Any] = {
        "localStatus": svc.call("njfu_status", {}),
        "probe": svc.probe_systems(),
        "checks": {},
    }

    try:
        res = svc.call("njfu_refresh_login", {"service": "jwxt"})
        report["checks"]["refresh_jwxt"] = {
            "ok": True,
            **{k: res[k] for k in ("tgcCookie", "expiresInDays", "reusedTgc", "trustedDevice", "sso") if k in res},
        }
    except NjfuError as e:
        report["checks"]["refresh_jwxt"] = e.to_dict(tool="refresh_jwxt")
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 1

    steps = [
        ("jw_calendar", "njfu_jw_calendar", {}),
        ("jw_modules", "njfu_jw_modules", {}),
        ("jw_profile", "njfu_jw_profile", {}),
        ("jw_schedule", "njfu_jw_schedule", {"format": "json"}),
        ("jw_grades", "njfu_jw_grades", {"kind": "course"}),
        ("jw_grades_level", "njfu_jw_grades", {"kind": "level"}),
        ("jw_exams", "njfu_jw_exams", {}),
        ("jw_plan", "njfu_jw_plan", {"kind": "execution"}),
        ("jw_plan_completion", "njfu_jw_plan", {"kind": "completion"}),
        ("jw_selection", "njfu_jw_selection", {"kind": "result"}),
        ("jw_certificates", "njfu_jw_certificates", {"mode": "history"}),
        ("ehall_card", "njfu_ehall_card", {"includeSummary": True}),
        ("ehall_notices_dept", "njfu_ehall_notices", {"scope": "dept", "limit": 5}),
        ("zhxg_leave_list", "njfu_zhxg_leave_list", {"pageSize": 10}),
        ("zhxg_leave_notifications", "njfu_zhxg_leave_notifications", {"limit": 10}),
        ("lib_profile", "njfu_lib_profile", {}),
        ("lib_loans_current", "njfu_lib_loans", {"kind": "current"}),
        ("lib_loans_history", "njfu_lib_loans", {"kind": "history", "limit": 5}),
        ("lib_search", "njfu_lib_search", {"mode": "search", "query": "Python", "limit": 3}),
        ("icard_summary", "njfu_icard_summary", {}),
        ("icard_bills", "njfu_icard_bills", {"limit": 5}),
        ("badminton_status", "njfu_badminton_status", {}),
        ("badminton_grid", "njfu_badminton_grid", {}),
        ("bus_schedules", "njfu_bus_schedules", {}),
        ("bus_records", "njfu_bus_records", {"scope": "all"}),
    ]

    any_failed = False
    for label, tool_name, args in steps:
        time.sleep(0.25)
        try:
            res = svc.call(tool_name, args)
            summary: dict[str, Any] = {"ok": True}
            for k in ("count", "total", "totalCourses", "totalCredits", "detectedPrefix", "mainPath", "semester"):
                if k in res:
                    summary[k] = res[k]
            if label == "jw_modules":
                summary["sampleModules"] = res.get("modules", [])[:15]
            report["checks"][label] = summary
        except NjfuError as e:
            any_failed = True
            report["checks"][label] = e.to_dict(tool=label)
            if e.kind in ("credential_invalid", "challenge_required", "circuit_open", "maintenance", "missing_credential"):
                break
        except Exception as e:
            any_failed = True
            report["checks"][label] = {"ok": False, "error": {"kind": "internal_error", "message": f"{type(e).__name__}: {e}"}}

    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if any_failed else 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="njfu-mcp", description="南京林业大学 MCP 服务")
    ap.add_argument("--http", action="store_true", help="以 Streamable HTTP 模式启动（端点 /mcp，支持手机与远程客户端）")
    ap.add_argument("--host", default=os.environ.get("NJFU_MCP_HOST", "127.0.0.1"), help="HTTP 监听地址，默认 127.0.0.1")
    ap.add_argument("--port", type=int, default=int(os.environ.get("NJFU_MCP_PORT", "8765")), help="HTTP 监听端口，默认 8765")
    ap.add_argument("--token", default=os.environ.get("NJFU_MCP_TOKEN", ""), help="HTTP Bearer 鉴权令牌（对外开放时必填）")
    ap.add_argument("--allow-insecure-no-auth", action="store_true", help="仅内网调试：允许非回环地址无鉴权监听")
    ap.add_argument("--login", action="store_true", help="终端一步登录（发短信 + 自动信任本机）")
    ap.add_argument("--status", action="store_true", help="离线检查凭据权限与熔断状态")
    ap.add_argument("--probe", action="store_true", help="无登录态检测公开入口连通性")
    ap.add_argument("--discover", action="store_true", help="全量只读接口连通验证（登录失败即止）")
    args = ap.parse_args(argv)

    svc = CampusService()
    if args.http:
        try:
            return serve_streamable_http(
                NjfuMcpServer(service=svc),
                host=args.host,
                port=args.port,
                token=args.token,
                allow_insecure_no_auth=args.allow_insecure_no_auth,
            )
        except ValueError as e:
            print(str(e), file=sys.stderr)
            return 2
    if args.login:
        try:
            print(json.dumps(svc.interactive_login(), ensure_ascii=False, indent=2))
            return 0
        except NjfuError as e:
            print(json.dumps(e.to_dict(tool="login"), ensure_ascii=False, indent=2), file=sys.stderr)
            return 1
    if args.status:
        print(json.dumps(svc.call("njfu_status", {"probe": args.probe}), ensure_ascii=False, indent=2))
        return 0
    if args.probe:
        print(json.dumps(svc.probe_systems(), ensure_ascii=False, indent=2))
        return 0
    if args.discover:
        return _run_discover(svc)

    try:
        return NjfuMcpServer(service=svc).serve_stdio()
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
