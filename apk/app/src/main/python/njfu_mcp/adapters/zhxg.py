"""智慧学工请假管理适配器（zhxgxt.njfu.edu.cn）：请假申请、销假、审批日志与流程通知。"""

from __future__ import annotations

import base64
import datetime
import html as htmllib
import http.cookiejar
import json
import random
import re
import time
from typing import Any, Optional
import urllib.parse

from ..auth import UiaAuthManager, ZHXG_SERVICE
from ..errors import AuthExpiredError, InvalidArgumentError, SchemaChangedError
from ..http_client import HttpResponse
from .base import CampusAdapter

ZHXG_ORIGIN = "https://zhxgxt.njfu.edu.cn"
ZHXG_DOMAIN = "zhxgxt.njfu.edu.cn"
ZHXG_HOME_REFERER = f"{ZHXG_ORIGIN}/swms/ehall/home/home.html"
ZHXG_API_PREFIX = "/swms/a"
LEAVE_APP_ID = "4a3e6cad8f45462da35511d8fd983d46"

_SWMS_C1 = "12345ABCDEFGHIJKLMNOPQRSTUVWXYZ"
_SWMS_C2 = "abcdefghijklmnopqrstuvwxyz67890"
_SWMS_SWAP = str.maketrans(_SWMS_C1 + _SWMS_C2, _SWMS_C2 + _SWMS_C1)

_AUDIT_STATUS_MAP = {
    "00": "提交",
    "01": "通过",
    "02": "退回",
    "03": "不通过",
    "04": "撤回",
    "05": "撤销",
    "99": "结束通过",
}

_DATETIME_RE = re.compile(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$")
_LEAVE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")


def swms_base64_encode(value: str, *, suffix: Optional[str] = None) -> str:
    """智慧学工参数编码（swmsbase64）。"""
    if not value:
        return value
    s = str(value)
    if s.startswith("swms121"):
        return s
    b64 = base64.b64encode(s.encode("utf-8")).decode("ascii")
    swapped = b64.translate(_SWMS_SWAP)
    bzw = suffix if suffix is not None else str(random.choice((1, 2)))
    return f"swms121{swapped}{bzw}".replace("=", "sdhs")


def swms_base64_decode(value: str) -> str:
    """智慧学工参数解码（swmsbase64）。"""
    if not value:
        return value
    s = str(value)
    if not s.startswith("swms121"):
        return s
    body = s[len("swms121") :].replace("sdhs", "=")
    if len(body) <= 1:
        return ""
    swapped = body[:-1].translate(_SWMS_SWAP)
    return base64.b64decode(swapped.encode("ascii")).decode("utf-8")


def swms_encode_params(data: dict[str, Any]) -> dict[str, Any]:
    """对请求表单/查询参数做 swmsbase64 编码。"""
    encoded: dict[str, Any] = {}
    for k, v in data.items():
        if v is None:
            encoded[k] = ""
        elif isinstance(v, list):
            encoded[k] = [swms_base64_encode(str(item)) for item in v]
        else:
            encoded[k] = swms_base64_encode(str(v))
    return encoded


def mask_phone(phone: str) -> str:
    """手机号 3+4 脱敏（例如 138****8000）。"""
    s = re.sub(r"\s+", "", phone or "")
    if re.fullmatch(r"1\d{10}", s):
        return s[:3] + "****" + s[-4:]
    if len(s) >= 7:
        return s[:3] + "****" + s[-2:]
    return s


def _clean_html(raw: str) -> str:
    txt = re.sub(r"<[^>]+>", " ", raw or "")
    return re.sub(r"\s+", " ", htmllib.unescape(txt)).strip()


def _parse_dt(text: str) -> Optional[datetime.datetime]:
    s = (text or "").strip()
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
        try:
            return datetime.datetime.strptime(s, fmt)
        except ValueError:
            continue
    return None


def _is_leave_notification(item: dict[str, Any]) -> bool:
    appid = str(item.get("appid") or "").strip()
    source = str(item.get("source") or "").strip()
    content = str(item.get("content") or "").strip()
    if appid == LEAVE_APP_ID:
        return True
    combined = f"{source} {content}"
    return any(kw in combined for kw in ("请假", "销假", "续假"))


def _classify_notification_stage(source: str, content: str) -> str:
    src = source or ""
    txt = content or ""
    if "销假提醒" in src or "及时进行销假" in txt or "请及时销假" in txt:
        return "report_back_reminder"
    is_report_back = "销假" in src or "销假" in txt
    if is_report_back:
        if "退回" in txt or "不通过" in txt or "驳回" in txt:
            return "report_back_rejected"
        if "通过" in txt:
            return "report_back_approved"
        if "提交" in txt:
            return "report_back_submitted"
        return "report_back_update"
    if "退回" in txt or "不通过" in txt or "驳回" in txt:
        return "leave_rejected"
    if "通过" in txt:
        return "leave_approved"
    if "提交" in txt:
        return "leave_submitted"
    if "撤回" in txt or "撤销" in txt:
        return "leave_cancelled"
    return "workflow_update"


def parse_leave_notifications(payload: Any, *, only_leave: bool = True) -> list[dict[str, Any]]:
    """解析 /cmobile/info/index 返回的流程通知，并按时间倒序排列。"""
    if not isinstance(payload, dict):
        return []
    page = payload.get("page") if isinstance(payload.get("page"), dict) else {}
    rows: list[tuple[int, str, dict[str, Any]]] = []
    for it in page.get("list") or []:
        if not isinstance(it, dict):
            continue
        if only_leave and not _is_leave_notification(it):
            continue
        wid = str(it.get("wid") or "").strip()
        source = str(it.get("source") or "").strip()
        content = str(it.get("content") or "").strip()
        formtime = str(it.get("formtime") or "").strip()
        if not source and "销假" in content:
            source = "销假提醒"
        try:
            sender_ts = int(it.get("sendertime") or 0)
        except (TypeError, ValueError):
            sender_ts = 0
        rec = {
            "id": wid,
            "source": source or "请假管理",
            "stage": _classify_notification_stage(source, content),
            "content": content,
            "time": formtime,
            "sender": str(it.get("sender") or "").strip(),
            "read": str(it.get("status") or "0") == "1",
            "appId": str(it.get("appid") or "").strip(),
        }
        rows.append((sender_ts, formtime, rec))
    rows.sort(key=lambda x: (x[0], x[1]), reverse=True)
    return [r[2] for r in rows]


def parse_notification_detail_html(html_text: str, notification_id: str = "") -> dict[str, Any]:
    """解析 /swms/a/xxgl/xxxqForm?wid=... 通知详情页。"""
    title_m = re.search(r'<h2[^>]+id=["\']notice_title["\'][^>]*>(.*?)</h2>', html_text or "", re.S | re.I)
    time_m = re.search(r'<li[^>]+id=["\']li_ctdate["\'][^>]*>(.*?)</li>', html_text or "", re.S | re.I)
    dept_m = re.search(r'<li[^>]+id=["\']li_dwmc["\'][^>]*>(.*?)</li>', html_text or "", re.S | re.I)
    desc_m = re.search(r'<li[^>]+id=["\']notice_desc["\'][^>]*>(.*?)</li>', html_text or "", re.S | re.I)
    if not (title_m or desc_m):
        raise SchemaChangedError("通知详情页缺少标题或正文结构", system="zhxg", detail=(html_text or "")[:200])
    title = _clean_html(title_m.group(1)) if title_m else ""
    desc = _clean_html(desc_m.group(1)) if desc_m else ""
    return {
        "id": notification_id,
        "title": title,
        "stage": _classify_notification_stage(title, desc),
        "department": _clean_html(dept_m.group(1)) if dept_m else "",
        "time": _clean_html(time_m.group(1)) if time_m else "",
        "content": desc,
    }


def parse_leave_table(html_text: str, *, table_kind: str = "leave") -> tuple[list[dict[str, Any]], int]:
    """解析 myqjmxlist（请假列表）或 myxjsqlist（销假列表）中的 #contentTable。"""
    m_tbl = re.search(r'<table[^>]+id=["\']contentTable["\'][^>]*>(.*?)</table>', html_text or "", re.S | re.I)
    if not m_tbl:
        raise SchemaChangedError(f"智慧学工页面缺少 #contentTable（{table_kind}）", system="zhxg", detail=(html_text or "")[:200])
    rows = re.findall(r"<tr[^>]*>(.*?)</tr>", m_tbl.group(1), re.S | re.I)
    if not rows:
        return [], 0

    headers = [_clean_html(c) for c in re.findall(r"<t[hd][^>]*>(.*?)</t[hd]>", rows[0], re.S | re.I)]
    header_idx = {h: i for i, h in enumerate(headers) if h}
    items: list[dict[str, Any]] = []

    for tr in rows[1:]:
        cells = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if not cells:
            continue
        texts = [_clean_html(c) for c in cells]
        if len(texts) == 1 and ("暂无" in texts[0] or "没有" in texts[0]):
            continue

        # 提取 wid（优先 checkbox，其次详情链接）
        wid = ""
        m_chk = re.search(r'name=["\']chk["\'][^>]*value=["\']([^"\']+)["\']', tr, re.I)
        if not m_chk:
            m_chk = re.search(r'value=["\']([A-Za-z0-9_-]{8,64})["\'][^>]*name=["\']chk["\']', tr, re.I)
        if m_chk:
            wid = m_chk.group(1).strip()
        if not wid:
            m_href = re.search(r'wid=([A-Za-z0-9_-]{8,64})', tr, re.I)
            if m_href:
                wid = m_href.group(1).strip()

        def col(name: str) -> str:
            idx = header_idx.get(name)
            return texts[idx] if idx is not None and idx < len(texts) else ""

        action_html = cells[header_idx["操作"]] if "操作" in header_idx and header_idx["操作"] < len(cells) else ""
        has_extend_btn = "xjsq(" in action_html

        rec: dict[str, Any] = {
            "id": wid,
            "studentNo": col("学号"),
            "name": col("姓名"),
            "college": col("学院"),
            "className": col("班级"),
            "major": col("专业"),
            "grade": col("年级"),
            "leaveType": col("请假类型"),
            "category": col("请假类别"),
            "applySource": col("申请的类型"),
            "counselor": col("辅导员"),
            "headTeacher": col("班主任"),
            "phone": mask_phone(col("联系电话")),
            "startTime": col("申请出校时间"),
            "endTime": col("预计返校时间"),
            "appliedAt": col("申请日期"),
            "auditStatus": col("审核状态"),
            "reportBackTime": col("销假时间"),
            "reportBackStatus": col("销假状态"),
        }
        if table_kind == "leave":
            rec["leaveId"] = wid
            rec["canExtend"] = has_extend_btn
        else:
            rec["reportBackId"] = wid
        items.append(rec)

    # 解析分页总条数（如 "共 6 条"）
    total = len(items)
    m_tot = re.search(r"共\s*(\d+)\s*条", html_text or "")
    if m_tot:
        try:
            total = int(m_tot.group(1))
        except ValueError:
            pass
    return items, total


def parse_leave_form_html(html_text: str) -> dict[str, Any]:
    """解析 qjmxmyform 或 xsxjxqForm 页面中的 #inputForm 全部字段与可用操作。"""
    m_form = re.search(r'<form[^>]+id=["\']inputForm["\'][^>]*>(.*?)</form>', html_text or "", re.S | re.I)
    if not m_form:
        raise SchemaChangedError("智慧学工表单页缺少 #inputForm", system="zhxg", detail=(html_text or "")[:200])
    form_html = m_form.group(1)

    fields: dict[str, str] = {}
    labels: dict[str, str] = {}

    for inp in re.findall(r"<input\b[^>]*>", form_html, re.I):
        m_n = re.search(r'\bname=["\']([^"\']+)["\']', inp, re.I)
        if not m_n:
            continue
        name = m_n.group(1).strip()
        itype_m = re.search(r'\btype=["\']([^"\']+)["\']', inp, re.I)
        itype = (itype_m.group(1).lower() if itype_m else "text")
        if itype in ("button", "submit", "reset", "file"):
            continue
        if itype in ("checkbox", "radio") and not re.search(r"\bchecked\b", inp, re.I):
            continue
        m_v = re.search(r'\bvalue=["\']([^"\']*)["\']', inp, re.I)
        val = htmllib.unescape(m_v.group(1)) if m_v else ""
        # 优先保留非空值，避免页面里同名只读镜像空 input 覆盖已填充字段
        if name not in fields or val != "":
            fields[name] = val

    for m_ta in re.finditer(r'<textarea\b[^>]*\bname=["\']([^"\']+)["\'][^>]*>(.*?)</textarea>', form_html, re.S | re.I):
        name = m_ta.group(1).strip()
        fields[name] = htmllib.unescape(m_ta.group(2)).strip()

    for m_sel in re.finditer(r'<select\b[^>]*\bname=["\']([^"\']+)["\'][^>]*>(.*?)</select>', form_html, re.S | re.I):
        name = m_sel.group(1).strip()
        body = m_sel.group(2)
        m_opt = re.search(r'<option[^>]*\bselected\b[^>]*value=["\']([^"\']*)["\'][^>]*>(.*?)</option>', body, re.S | re.I)
        if not m_opt:
            m_opt = re.search(r'<option[^>]*value=["\']([^"\']*)["\'][^>]*\bselected\b[^>]*>(.*?)</option>', body, re.S | re.I)
        if m_opt:
            fields[name] = htmllib.unescape(m_opt.group(1))
            labels[name] = _clean_html(m_opt.group(2))

    # 解析页面展示文案（<label id="xxx_show">...</label> 或 span/div）
    for m_lbl in re.finditer(r'<(?:label|span|div)\b[^>]*\bid=["\']([a-zA-Z0-9_]+)_show["\'][^>]*>(.*?)</(?:label|span|div)>', form_html, re.S | re.I):
        key = m_lbl.group(1)
        val = _clean_html(m_lbl.group(2))
        if val:
            labels[key] = val

    # 识别表单页实际渲染的操作按钮（覆盖 onclick="..." 与 href="javascript:..."）
    available_actions: list[str] = []
    if re.search(r'(?:onclick|href)=["\'][^"\']*tijiao\(', html_text or "", re.I):
        available_actions.append("submit")
    if re.search(r'id=["\']btnSubmit["\']', html_text or "", re.I):
        available_actions.append("save_draft")
    if re.search(r'(?:onclick|href)=["\'][^"\']*chehui\(', html_text or "", re.I):
        available_actions.append("withdraw")
    if re.search(r'(?:onclick|href)=["\'][^"\']*chexiao\(', html_text or "", re.I):
        available_actions.append("cancel")

    # 读取服务端注入的正确申请日期（DOMContentLoaded var correctTime = '...'）
    m_ct = re.search(r"var\s+correctTime\s*=\s*['\"]([^'\"]+)['\"]", html_text or "")
    if m_ct and m_ct.group(1).strip():
        labels["sqrq"] = m_ct.group(1).strip()

    return {
        "fields": fields,
        "labels": labels,
        "availableActions": available_actions,
    }


def parse_audit_log(payload: Any) -> list[dict[str, Any]]:
    """解析 /swms/a/cq/custQuery/shrzList 返回的审批节点日志，按时间正序排列。"""
    if not isinstance(payload, list):
        return []
    steps: list[tuple[int, str, dict[str, Any]]] = []
    for item in payload:
        if not isinstance(item, dict):
            continue
        code = str(item.get("shzt") or "").strip()
        action = str(item.get("shztmc") or _AUDIT_STATUS_MAP.get(code) or code).strip()
        shsj = str(item.get("shsj") or "").strip()
        czrq = str(item.get("czrq") or "").strip()
        try:
            px = int(item.get("shpx") or 0)
        except (TypeError, ValueError):
            px = 0
        steps.append(
            (
                px,
                czrq or shsj,
                {
                    "business": str(item.get("ywzlmc") or "").strip(),
                    "node": str(item.get("lcztmc") or "申请").strip(),
                    "action": action,
                    "actionCode": code,
                    "operator": str(item.get("shrxm") or item.get("czry") or "").strip(),
                    "time": shsj or czrq,
                    "operatedAt": czrq or shsj,
                    "comment": str(item.get("shyj") or "").strip(),
                },
            )
        )
    steps.sort(key=lambda x: (x[0], x[1]))
    return [s[2] for s in steps]


def correlate_leave_notifications(
    notifications: list[dict[str, Any]],
    *,
    start_time: str = "",
    end_time: str = "",
    applied_at: str = "",
    leave_type: str = "",
    report_back_time: str = "",
    audit_trail: Optional[list[dict[str, Any]]] = None,
) -> list[dict[str, Any]]:
    """将流程通知关联到具体请假单，按时间正序返回该请假的全流程通知。"""
    if not notifications:
        return []

    audit_dts: list[datetime.datetime] = []
    for step in audit_trail or []:
        for key in ("operatedAt", "time"):
            dt = _parse_dt(str(step.get(key) or ""))
            if dt is not None:
                audit_dts.append(dt)

    applied_dt = _parse_dt(applied_at)
    end_dt = _parse_dt(end_time)
    rb_dt = _parse_dt(report_back_time)
    span_token = f"{start_time}至{end_time}" if (start_time and end_time) else ""

    matched: list[dict[str, Any]] = []
    seen: set[str] = set()
    for n in notifications:
        nid = str(n.get("id") or f"{n.get('time')}|{n.get('content')}")
        if nid in seen:
            continue
        content = str(n.get("content") or "")
        source = str(n.get("source") or "")
        ndt = _parse_dt(str(n.get("time") or ""))

        hit = False
        # 1. 销假提醒文本直接包含起止时间段
        if span_token and span_token in content:
            hit = True
        # 2. 通知时间戳与审核日志节点精确吻合（±180 秒）
        elif ndt is not None and any(abs((ndt - adt).total_seconds()) <= 180 for adt in audit_dts):
            hit = True
        # 3. 属于该请假周期及销假窗口内的请假/销假流程通知
        elif ndt is not None and applied_dt is not None:
            win_start = applied_dt - datetime.timedelta(minutes=5)
            anchor_end = max([d for d in (rb_dt, end_dt, applied_dt) if d is not None])
            win_end = anchor_end + datetime.timedelta(hours=72)
            if win_start <= ndt <= win_end:
                if "销假" in source or "销假" in content:
                    # 若销假通知中带有其他起止时间，排除非本单的提醒
                    m_other = re.search(r"(\d{4}-\d{2}-\d{2} \d{2}:\d{2})至(\d{4}-\d{2}-\d{2} \d{2}:\d{2})", content)
                    if not m_other or (span_token and span_token in content):
                        hit = True
                elif not leave_type or leave_type in content:
                    hit = True

        if hit:
            seen.add(nid)
            matched.append(n)

    matched.sort(key=lambda x: str(x.get("time") or ""))
    return matched


def _extract_server_tip(html_text: str) -> str:
    """从智慧学工提交后返回的 HTML 中提取真实服务端提示（忽略附件上传组件内置 JS 文案）。"""
    if not html_text:
        return ""
    for pat in (
        r'id=["\']messageBox["\'][^>]*>(.*?)</div>',
        r'id=["\']messageBox["\'][^>]*>(.*?)</label>',
        r'top\.\$\.jBox\.tip\(\s*["\']([^"\']+)["\']',
        r'var\s+message\s*=\s*["\']([^"\']+)["\']',
    ):
        m = re.search(pat, html_text, re.S | re.I)
        if m:
            txt = _clean_html(m.group(1))
            if txt and txt not in ("输入有误，请先更正。", "上传成功！", "上传失败！"):
                return txt
    return ""


def _safe_leave_summary(fields: dict[str, str], labels: dict[str, str]) -> dict[str, Any]:
    """将表单隐藏字段与展示标签收敛为安全脱敏的请假详情（绝不输出身份证号）。"""
    def pick(key: str, *, prefer_label: bool = True) -> str:
        if prefer_label and labels.get(key):
            return labels[key]
        return fields.get(key) or labels.get(key) or ""

    return {
        "leaveId": fields.get("wid", ""),
        "studentNo": pick("xh"),
        "name": pick("xm"),
        "gender": pick("xb"),
        "college": pick("dw"),
        "major": pick("zy"),
        "className": pick("bj"),
        "grade": pick("nj"),
        "counselor": pick("fdyxm"),
        "headTeacher": fields.get("bzrxm", ""),
        "leaveType": pick("qjlx"),
        "leaveTypeCode": fields.get("qjlx", ""),
        "category": pick("qjlb"),
        "categoryCode": fields.get("qjlb", ""),
        "applySource": pick("sqlx"),
        "phone": mask_phone(fields.get("sjh") or labels.get("sjh") or ""),
        "startTime": fields.get("qjkssj") or labels.get("qjkssj") or "",
        "endTime": fields.get("qjjssj") or labels.get("qjjssj") or "",
        "durationHours": fields.get("qjscxs", ""),
        "reason": fields.get("sqly", ""),
        "destination": fields.get("xxdq", ""),
        "parentNotified": (fields.get("jzsfzx") == "1") or (labels.get("jzsfzx") == "是"),
        "isExtension": fields.get("sfxj") == "1",
        "originalLeaveId": fields.get("yqjid", ""),
        "appliedAt": labels.get("sqrq") or fields.get("sqrq") or "",
        "auditStatus": pick("shzt"),
        "auditStatusCode": fields.get("shzt", ""),
        "reportBackTime": fields.get("xjsj") or labels.get("xjsj") or "",
        "reportBackStatus": pick("xjzt"),
    }


def _match_status_filter(record: dict[str, Any], status: str) -> bool:
    if status == "all":
        return True
    audit = record.get("auditStatus", "")
    rb = record.get("reportBackStatus", "")
    if status == "approved":
        return "通过" in audit and "不通过" not in audit
    if status == "pending":
        return "待" in audit or "审核中" in audit or "审批中" in audit
    if status == "rejected":
        return "退回" in audit or "不通过" in audit or "驳回" in audit
    if status == "draft":
        return audit in ("", "申请", "草稿", "未提交")
    if status == "unreported":
        return ("通过" in audit and "不通过" not in audit) and ("已销假" not in rb)
    return True


def _validate_leave_id(val: str, field_name: str = "leaveId") -> str:
    s = (val or "").strip()
    if not _LEAVE_ID_RE.match(s):
        raise InvalidArgumentError(f"{field_name} 格式不合法")
    return s


def _validate_dt_str(val: str, field_name: str) -> datetime.datetime:
    s = (val or "").strip()
    if not _DATETIME_RE.match(s):
        raise InvalidArgumentError(f"{field_name} 格式须为 YYYY-MM-DD HH:MM（例如 2026-12-25 09:00）")
    dt = _parse_dt(s)
    if dt is None:
        raise InvalidArgumentError(f"{field_name} 不是合法日期时间：{s}")
    return dt


class ZhxgAdapter(CampusAdapter):
    """南京林业大学智慧学工系统（zhxgxt.njfu.edu.cn）请假全流程适配器。"""

    system_id = "zhxg"
    origin = ZHXG_ORIGIN
    domain = ZHXG_DOMAIN
    service_url = ZHXG_SERVICE
    requires_intranet = False

    def __init__(
        self,
        auth: UiaAuthManager,
        *,
        origin: str = ZHXG_ORIGIN,
        service_url: str = ZHXG_SERVICE,
        opener_factory=None,
    ) -> None:
        super().__init__(auth, origin=origin, service_url=service_url, opener_factory=opener_factory)

    def is_unauthenticated(self, res: HttpResponse) -> bool:
        if super().is_unauthenticated(res):
            return True
        if "/swms/ehall/home/home.html" in (res.url or ""):
            return True
        txt = res.text.strip()
        if '"loginName":"NoUser"' in txt or '"loginName": "NoUser"' in txt:
            return True
        if txt.startswith("<") and ("uia.njfu.edu.cn/authserver/login" in txt or 'id="fm1"' in txt):
            return True
        return False

    def _post_api(
        self,
        jar: http.cookiejar.CookieJar,
        subpath: str,
        form_data: Optional[dict[str, Any]] = None,
        *,
        encode_swms: bool = False,
        allow_empty: bool = False,
        referer: str = ZHXG_HOME_REFERER,
    ) -> Any:
        payload = swms_encode_params(form_data or {}) if encode_swms else (form_data or {})
        res = self.request_raw(
            jar,
            ZHXG_API_PREFIX + subpath,
            method="POST",
            form_data=payload,
            referer=referer,
            headers={
                "X-Requested-With": "XMLHttpRequest",
                "Accept": "application/json, text/javascript, */*; q=0.01",
            },
        )
        raw = res.text.strip()
        if not raw:
            if allow_empty:
                return {}
            raise SchemaChangedError(f"智慧学工接口 {subpath} 返回空响应", system="zhxg")
        try:
            data = json.loads(raw)
        except json.JSONDecodeError as e:
            raise SchemaChangedError(f"智慧学工接口 {subpath} 未返回合法 JSON", system="zhxg", detail=raw[:200]) from e
        if isinstance(data, dict) and data.get("loginName") == "NoUser":
            raise AuthExpiredError("智慧学工会话失效（NoUser）", system="zhxg")
        return data

    def _fetch_notifications_bundle(
        self,
        jar: http.cookiejar.CookieJar,
        *,
        limit: int = 30,
        only_leave: bool = True,
    ) -> tuple[int, list[dict[str, Any]]]:
        unread_raw = self._post_api(jar, "/info/info/unreadnumber", allow_empty=True)
        unread = int((unread_raw.get("infos") or {}).get("unreadnumber") or 0) if isinstance(unread_raw, dict) else 0
        ps = str(max(1, min(100, limit)))
        msg_raw = self._post_api(jar, "/cmobile/info/index", {"pageNo": "1", "pageSize": ps}, allow_empty=True)
        items = parse_leave_notifications(msg_raw, only_leave=only_leave)
        return unread, items

    def _fetch_leave_and_report_back_lists(
        self,
        jar: http.cookiejar.CookieJar,
        *,
        page: int = 1,
        page_size: int = 20,
    ) -> tuple[list[dict[str, Any]], int, list[dict[str, Any]]]:
        ps = max(1, min(100, page_size))
        pg = max(1, page)
        if pg == 1 and ps == 10:
            res_q = self.request_raw(jar, f"{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist", referer=ZHXG_HOME_REFERER)
            res_x = self.request_raw(jar, f"{ZHXG_API_PREFIX}/qjgl/xsxj/myxjsqlist", referer=ZHXG_HOME_REFERER)
        else:
            params = swms_encode_params({"pageNo": str(pg), "pageSize": str(ps), "tjqyxy": "0"})
            res_q = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist",
                method="POST",
                form_data=params,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist",
            )
            res_x = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/xsxj/myxjsqlist",
                method="POST",
                form_data=params,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/xsxj/myxjsqlist",
            )

        leaves, total = parse_leave_table(res_q.text, table_kind="leave")
        rbs, _ = parse_leave_table(res_x.text, table_kind="report_back")

        # 按 (appliedAt, startTime, endTime) 将销假单 ID 关联到对应请假单
        rb_index: dict[tuple[str, str, str], dict[str, Any]] = {}
        for rb in rbs:
            key = (rb.get("appliedAt", ""), rb.get("startTime", ""), rb.get("endTime", ""))
            if any(key) and key not in rb_index:
                rb_index[key] = rb

        for lv in leaves:
            key = (lv.get("appliedAt", ""), lv.get("startTime", ""), lv.get("endTime", ""))
            matched_rb = rb_index.get(key)
            if matched_rb:
                lv["reportBackId"] = matched_rb.get("reportBackId", "")
                lv["reportBackAuditStatus"] = matched_rb.get("auditStatus", "")
            else:
                lv["reportBackId"] = ""
                lv["reportBackAuditStatus"] = ""

        return leaves, total, rbs

    def _resolve_report_back_id(
        self,
        jar: http.cookiejar.CookieJar,
        leave_id: str,
        report_back_id: str = "",
    ) -> tuple[str, dict[str, Any]]:
        """定位并核验与 leave_id 匹配的销假单表单（通过 qjxxid == leave_id 严格确认）。"""
        if report_back_id:
            rb_id = _validate_leave_id(report_back_id, "reportBackId")
            res = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/xsxj/xsxjxqForm?wid={urllib.parse.quote(rb_id)}",
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/xsxj/myxjsqlist",
            )
            parsed = parse_leave_form_html(res.text)
            if leave_id and parsed["fields"].get("qjxxid") and parsed["fields"]["qjxxid"] != leave_id:
                raise InvalidArgumentError(f"销假单 {rb_id} 不属于请假单 {leave_id}")
            return rb_id, parsed

        leaves, _, rbs = self._fetch_leave_and_report_back_lists(jar, page=1, page_size=50)
        candidates: list[str] = []
        for lv in leaves:
            if lv.get("leaveId") == leave_id and lv.get("reportBackId"):
                candidates.append(lv["reportBackId"])
        for rb in rbs:
            rid = rb.get("reportBackId", "")
            if rid and rid not in candidates:
                candidates.append(rid)

        for cid in candidates[:10]:
            res = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/xsxj/xsxjxqForm?wid={urllib.parse.quote(cid)}",
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/xsxj/myxjsqlist",
            )
            parsed = parse_leave_form_html(res.text)
            if parsed["fields"].get("qjxxid") == leave_id:
                return cid, parsed

        raise InvalidArgumentError(f"未找到请假单 {leave_id} 对应的销假记录（可能尚未审批通过或暂无待销假单）")

    def list_leaves(
        self,
        *,
        status: str = "all",
        page: int = 1,
        page_size: int = 20,
        include_notifications: bool = True,
    ) -> dict[str, Any]:
        if status not in ("all", "pending", "approved", "rejected", "draft", "unreported"):
            raise InvalidArgumentError("status 仅支持 all / pending / approved / rejected / draft / unreported")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            leaves, total, _ = self._fetch_leave_and_report_back_lists(jar, page=page, page_size=page_size)
            filtered = [lv for lv in leaves if _match_status_filter(lv, status)]

            payload: dict[str, Any] = {
                "statusFilter": status,
                "page": page,
                "pageSize": page_size,
                "total": total,
                "count": len(filtered),
                "leaves": filtered,
            }
            if include_notifications:
                unread, notifs = self._fetch_notifications_bundle(jar, limit=30, only_leave=True)
                payload["unreadNotificationCount"] = unread
                payload["notifications"] = notifs[:15]
                payload["notificationCount"] = len(notifs)
            return self.envelope(**payload)

        return self.authenticated(action)

    def get_leave_detail(
        self,
        *,
        leave_id: str,
        include_report_back: bool = True,
        include_notifications: bool = True,
    ) -> dict[str, Any]:
        lid = _validate_leave_id(leave_id, "leaveId")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            res = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?wid={urllib.parse.quote(lid)}",
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist",
            )
            parsed = parse_leave_form_html(res.text)
            detail = _safe_leave_summary(parsed["fields"], parsed["labels"])
            if not detail["leaveId"]:
                detail["leaveId"] = lid
            detail["availableActions"] = parsed["availableActions"]

            # 拉取请假审批流程日志
            audit_raw = self._post_api(
                jar,
                "/cq/custQuery/shrzList",
                {"ywzj": lid, "lcdm": "QJLX"},
                allow_empty=True,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?wid={urllib.parse.quote(lid)}",
            )
            audit_trail = parse_audit_log(audit_raw)

            payload: dict[str, Any] = {
                "leave": detail,
                "auditTrail": audit_trail,
            }

            if include_report_back:
                try:
                    rb_id, rb_parsed = self._resolve_report_back_id(jar, lid)
                    rb_fields = rb_parsed["fields"]
                    rb_labels = rb_parsed["labels"]
                    payload["reportBack"] = {
                        "reportBackId": rb_id,
                        "leaveId": rb_fields.get("qjxxid") or lid,
                        "reportBackTime": rb_fields.get("xjsj") or rb_labels.get("xjsj") or "",
                        "reportBackStatus": rb_labels.get("xjzt") or rb_fields.get("xjzt") or "",
                        "auditStatus": rb_labels.get("shzt") or rb_fields.get("shzt") or "",
                        "auditStatusCode": rb_fields.get("shzt", ""),
                        "availableActions": rb_parsed["availableActions"],
                    }
                except InvalidArgumentError:
                    payload["reportBack"] = None

            if include_notifications:
                unread, all_notifs = self._fetch_notifications_bundle(jar, limit=50, only_leave=True)
                matched = correlate_leave_notifications(
                    all_notifs,
                    start_time=detail["startTime"],
                    end_time=detail["endTime"],
                    applied_at=detail["appliedAt"],
                    leave_type=detail["leaveType"],
                    report_back_time=detail["reportBackTime"],
                    audit_trail=audit_trail,
                )
                payload["unreadNotificationCount"] = unread
                payload["notifications"] = matched
                payload["notificationCount"] = len(matched)

            return self.envelope(**payload)

        return self.authenticated(action)

    def get_leave_notifications(
        self,
        *,
        limit: int = 20,
        only_unread: bool = False,
        leave_id: str = "",
        notification_id: str = "",
    ) -> dict[str, Any]:
        if notification_id:
            nid = _validate_leave_id(notification_id, "notificationId")

            def detail_action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/xxgl/xxxqForm?wid={urllib.parse.quote(nid)}",
                    referer=ZHXG_HOME_REFERER,
                )
                return self.envelope(notification=parse_notification_detail_html(res.text, nid))

            return self.authenticated(detail_action)

        lid = _validate_leave_id(leave_id, "leaveId") if leave_id else ""

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            fetch_n = max(limit, 50) if (only_unread or lid) else limit
            unread, notifs = self._fetch_notifications_bundle(jar, limit=fetch_n, only_leave=True)
            if lid:
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?wid={urllib.parse.quote(lid)}",
                    referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist",
                )
                parsed = parse_leave_form_html(res.text)
                detail = _safe_leave_summary(parsed["fields"], parsed["labels"])
                audit_raw = self._post_api(jar, "/cq/custQuery/shrzList", {"ywzj": lid, "lcdm": "QJLX"}, allow_empty=True)
                audit_trail = parse_audit_log(audit_raw)
                notifs = correlate_leave_notifications(
                    notifs,
                    start_time=detail["startTime"],
                    end_time=detail["endTime"],
                    applied_at=detail["appliedAt"],
                    leave_type=detail["leaveType"],
                    report_back_time=detail["reportBackTime"],
                    audit_trail=audit_trail,
                )
            if only_unread:
                notifs = [n for n in notifs if not n.get("read")]
            notifs = notifs[: max(1, min(100, limit))]
            return self.envelope(
                unreadCount=unread,
                leaveId=lid or None,
                onlyUnread=only_unread,
                count=len(notifs),
                notifications=notifs,
            )

        return self.authenticated(action)

    def apply_leave(
        self,
        *,
        start_time: str,
        end_time: str,
        reason: str,
        destination: str,
        category: str = "事假",
        phone: str = "",
        parent_notified: bool = True,
        leave_type_code: str = "",
        extend_leave_id: str = "",
        save_draft: bool = False,
        dry_run: bool = True,
    ) -> dict[str, Any]:
        dt_start = _validate_dt_str(start_time, "startTime")
        dt_end = _validate_dt_str(end_time, "endTime")
        if dt_end <= dt_start:
            raise InvalidArgumentError("endTime（预计返校时间）必须晚于 startTime（申请出校时间）")

        clean_reason = (reason or "").strip()
        clean_dest = (destination or "").strip()
        if not clean_reason:
            raise InvalidArgumentError("reason（外出事由）不能为空")
        if not clean_dest:
            raise InvalidArgumentError("destination（外出地点）不能为空")
        if not parent_notified:
            raise InvalidArgumentError("必须确认 parentNotified=true（本人承诺：家长已知悉并对本人请假期间安全负责）")

        yqjid = _validate_leave_id(extend_leave_id, "extendLeaveId") if extend_leave_id else ""
        sfxj = "1" if yqjid else ""

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            add_referer = f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/addQjmxForm"
            if yqjid:
                add_referer += f"?yqjid={urllib.parse.quote(yqjid)}&sfxj=1"

            # Step 1: 获取可用请假类别，将名称或代码解析为服务端 lxdm
            lb_raw = self._post_api(jar, "/qjgl/qjlx/findKsqQjlb", {}, referer=add_referer)
            categories = [
                {"code": str(it.get("lxdm") or ""), "name": str(it.get("lxmc") or "").strip()}
                for it in (lb_raw.get("list") or [])
                if isinstance(it, dict) and it.get("lxdm")
            ]
            if not categories:
                raise SchemaChangedError("未获取到可用的请假类别列表", system="zhxg")

            cat_in = (category or "事假").strip()
            chosen_cat = next((c for c in categories if c["code"] == cat_in or c["name"] == cat_in), None)
            if not chosen_cat:
                valid = " / ".join(f"{c['name']}({c['code']})" for c in categories)
                raise InvalidArgumentError(f"不支持的请假类别「{cat_in}」，可选：{valid}")

            # Step 2: 根据起止时间与请假类别匹配可用请假类型（qjlx）
            lx_raw = self._post_api(
                jar,
                "/qjgl/qjlx/findKsqQjlx",
                {"qjkssj": start_time, "qjjssj": end_time, "qjlb": chosen_cat["code"], "sfxj": sfxj},
                encode_swms=True,
                referer=add_referer,
            )
            matched_types = [
                {
                    "code": str(it.get("lxdm") or ""),
                    "name": str(it.get("lxmc") or "").strip(),
                    "maxDays": it.get("ts"),
                    "minDays": it.get("zxts"),
                }
                for it in (lx_raw.get("list") or [])
                if isinstance(it, dict) and it.get("lxdm")
            ]
            qjts = lx_raw.get("qjts")
            if not matched_types:
                raise InvalidArgumentError(f"没有匹配当前请假时长（约 {qjts} 天）的可申请请假类型")

            if leave_type_code:
                chosen_type = next(
                    (t for t in matched_types if t["code"] == leave_type_code or t["name"] == leave_type_code),
                    None,
                )
                if not chosen_type:
                    valid_t = " / ".join(f"{t['name']}({t['code']})" for t in matched_types)
                    raise InvalidArgumentError(f"leaveTypeCode「{leave_type_code}」不匹配当前时长，可选：{valid_t}")
            elif len(matched_types) == 1:
                chosen_type = matched_types[0]
            else:
                valid_t = " / ".join(f"{t['name']}({t['code']})" for t in matched_types)
                raise InvalidArgumentError(f"当前时长匹配多个请假类型，请通过 leaveTypeCode 指定：{valid_t}")

            # Step 3: 服务端校验是否存在未销假记录或不在可申请时间窗
            xj_check = self._post_api(
                jar,
                "/qjgl/qjlx/XjztByQjlx",
                {
                    "shzt": "0",
                    "qjlx": chosen_type["code"],
                    "sfxj": sfxj,
                    "yqjid": yqjid,
                    "qjkssj": start_time,
                    "qjjssj": end_time,
                },
                encode_swms=True,
                referer=add_referer,
            )
            if isinstance(xj_check, dict):
                if xj_check.get("msg") == "no":
                    raise InvalidArgumentError("存在未销假的请假流程，请先完成销假后再申请新请假")
                if xj_check.get("msg") == "nosj":
                    raise InvalidArgumentError(f"当前时间不在可申请的时间范围内：{xj_check.get('tsmsg') or ''}".rstrip("："))

            # Step 4: 拉取空白申请表（只读渲染，不落库）与学生默认信息，并执行天数校验
            ins_res = self.request_raw(
                jar,
                f"{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?doWhat=insert",
                method="POST",
                form_data={
                    "sfxj": sfxj,
                    "yqjid": yqjid,
                    "qjkssj": start_time,
                    "qjjssj": end_time,
                    "qjlb": chosen_cat["code"],
                    "qjlx": chosen_type["code"],
                },
                referer=add_referer,
            )
            form_parsed = parse_leave_form_html(ins_res.text)
            fields = dict(form_parsed["fields"])
            xsid = fields.get("xsid") or fields.get("xh") or ""

            if not xsid:
                uinfo = self._post_api(jar, "/ehall/userAuth")
                xsid = str(uinfo.get("loginName") or uinfo.get("xh") or "").strip()
            if not xsid:
                raise SchemaChangedError("无法从空白请假表单读取学号 xsid", system="zhxg")

            st_raw = self._post_api(
                jar,
                "/cq/custQuery/getStudentData",
                {"xh": xsid},
                encode_swms=True,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?doWhat=insert",
            )
            if not isinstance(st_raw, dict) or str(st_raw.get("res")) != "0" or not isinstance(st_raw.get("xsxx"), dict):
                raise SchemaChangedError("读取学工学生基础信息失败", system="zhxg")
            xsxx = st_raw["xsxx"]

            # 按浏览器 getxsxx() 补齐表单字段
            actual_phone = (phone or "").strip() or str(xsxx.get("sjh") or "").strip()
            if not actual_phone:
                raise InvalidArgumentError("未能自动获取默认联系电话，请显式传入 phone 参数")

            fields.update(
                {
                    "xsid": str(xsxx.get("xsid") or xsid),
                    "xh": str(xsxx.get("xh") or xsid),
                    "xm": str(xsxx.get("xm") or ""),
                    "xb": str(xsxx.get("xbb") or fields.get("xb") or ""),
                    "sfzjh": str(xsxx.get("sfzjh") or ""),
                    "xlcc": str(xsxx.get("xlcc") or ""),
                    "dw": str(xsxx.get("dw") or xsxx.get("dwmc") or ""),
                    "bj": str(xsxx.get("bjdm") or xsxx.get("bjmc") or ""),
                    "nj": str(xsxx.get("xznj") or xsxx.get("nj") or ""),
                    "zy": str(xsxx.get("zydm") or xsxx.get("zy") or ""),
                    "fdyxm": str(xsxx.get("fdyxm") or fields.get("fdyxm") or ""),
                    "bzrxm": str(xsxx.get("bzrxm") or fields.get("bzrxm") or ""),
                    "sqr": str(xsxx.get("xh") or xsid),
                    "qjlx": chosen_type["code"],
                    "qjlb": chosen_cat["code"],
                    "sqlx": fields.get("sqlx") or "1",
                    "sjh": actual_phone,
                    "qjkssj": start_time,
                    "qjjssj": end_time,
                    "sqly": clean_reason,
                    "xxdq": clean_dest,
                    "jzsfzx": "1",
                    "sfxj": "1" if yqjid else (fields.get("sfxj") or "0"),
                    "yqjid": yqjid,
                }
            )

            # 天数上下限校验（与表单 submitHandler 一致）
            ts_check = self._post_api(
                jar,
                "/qjgl/qjlx/checkQjts",
                {"qjlx": chosen_type["code"], "qjkssj": start_time, "qjjssj": end_time},
                encode_swms=True,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?doWhat=insert",
            )
            if isinstance(ts_check, dict):
                if ts_check.get("error") == "min":
                    raise InvalidArgumentError(f"当前请假天数小于下限（{ts_check.get('zxts')} 天），无法提交")
                if ts_check.get("error") == "max":
                    raise InvalidArgumentError(f"当前请假天数超过上限（{ts_check.get('ts')} 天），无法提交")

            new_wid = fields.get("wid", "")
            preview = {
                "leaveId": new_wid,
                "studentNo": fields["xh"],
                "name": fields["xm"],
                "college": str(xsxx.get("dwmc") or fields["dw"]),
                "className": str(xsxx.get("bjmc") or fields["bj"]),
                "counselor": fields["fdyxm"],
                "category": chosen_cat["name"],
                "categoryCode": chosen_cat["code"],
                "leaveType": chosen_type["name"],
                "leaveTypeCode": chosen_type["code"],
                "durationDays": qjts,
                "durationHours": fields.get("qjscxs", ""),
                "startTime": start_time,
                "endTime": end_time,
                "reason": clean_reason,
                "destination": clean_dest,
                "phone": mask_phone(actual_phone),
                "parentNotified": True,
                "isExtension": bool(yqjid),
                "originalLeaveId": yqjid or None,
                "submitMode": "draft" if save_draft else "submit",
            }

            if dry_run:
                return self.envelope(
                    dryRun=True,
                    submitted=False,
                    checksPassed=True,
                    availableCategories=categories,
                    matchedLeaveTypes=matched_types,
                    preview=preview,
                    hint="已整理好请假信息（尚未提交）。待用户确认后传 dryRun=false 提交。",
                )

            # Step 5: 编码并提交审批（/tijiao）或仅存草稿（/qjmxmysave）
            target_subpath = "/qjgl/qjlx/qjmxmysave" if save_draft else "/qjgl/qjlx/tijiao"
            encoded_fields = swms_encode_params(fields)
            submit_res = self.request_raw(
                jar,
                ZHXG_API_PREFIX + target_subpath,
                method="POST",
                form_data=encoded_fields,
                referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?doWhat=insert",
            )
            tip = _extract_server_tip(submit_res.text)
            if tip and any(bad in tip for bad in ("失败", "错误", "不能", "未销假", "必须填写", "超过", "小于")):
                raise InvalidArgumentError(f"智慧学工拒绝提交：{tip}")

            # 稍等片刻确保后端流程通知落库，随后回查新请假单、审批日志与对应流程通知
            time.sleep(0.5)
            leaves, _, _ = self._fetch_leave_and_report_back_lists(jar, page=1, page_size=10)
            created = next((lv for lv in leaves if lv.get("leaveId") == new_wid), None)
            if created is None:
                created = next(
                    (lv for lv in leaves if lv.get("startTime") == start_time and lv.get("endTime") == end_time),
                    None,
                )
            if created is None:
                raise SchemaChangedError(
                    "提交请求已发送，但未在「我的请假」列表中查到新建记录，请在智慧学工核对",
                    system="zhxg",
                    detail=tip or submit_res.text[:200],
                )
            actual_wid = (created or {}).get("leaveId") or new_wid
            audit_raw = (
                self._post_api(jar, "/cq/custQuery/shrzList", {"ywzj": actual_wid, "lcdm": "QJLX"}, allow_empty=True)
                if actual_wid
                else []
            )
            audit_trail = parse_audit_log(audit_raw)
            unread, notifs = self._fetch_notifications_bundle(jar, limit=15, only_leave=True)
            matched_notifs = correlate_leave_notifications(
                notifs,
                start_time=start_time,
                end_time=end_time,
                applied_at=(created or {}).get("appliedAt") or datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
                leave_type=chosen_type["name"],
                audit_trail=audit_trail,
            )

            return self.envelope(
                dryRun=False,
                submitted=True,
                submitMode="draft" if save_draft else "submit",
                serverTip=tip or ("已保存请假草稿" if save_draft else "已提交请假申请"),
                leave=created or preview,
                auditTrail=audit_trail,
                unreadNotificationCount=unread,
                notifications=matched_notifs or notifs[:5],
            )

        return self.authenticated(action)

    def leave_action(
        self,
        *,
        action: str,
        leave_id: str,
        report_back_id: str = "",
        return_time: str = "",
        save_draft: bool = False,
        dry_run: bool = True,
    ) -> dict[str, Any]:
        valid_actions = (
            "report_back",
            "submit_draft",
            "withdraw",
            "cancel",
            "delete_draft",
            "withdraw_report_back",
            "cancel_report_back",
        )
        if action not in valid_actions:
            raise InvalidArgumentError("action 仅支持 " + " / ".join(valid_actions))

        lid = _validate_leave_id(leave_id, "leaveId")
        rb_time_clean = (return_time or "").strip()
        if action == "report_back" and rb_time_clean:
            _validate_dt_str(rb_time_clean, "returnTime")

        def run(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            # A. 销假相关操作
            if action in ("report_back", "withdraw_report_back", "cancel_report_back"):
                rb_id, rb_parsed = self._resolve_report_back_id(jar, lid, report_back_id)
                rb_fields = dict(rb_parsed["fields"])
                rb_labels = rb_parsed["labels"]
                rb_status = rb_labels.get("xjzt") or rb_fields.get("xjzt") or ""
                rb_audit = rb_labels.get("shzt") or rb_fields.get("shzt") or ""

                if action == "report_back":
                    if "已销假" in rb_status and rb_fields.get("shzt") == "99":
                        raise InvalidArgumentError(f"该请假单（{lid}）已完成销假并审核通过，无需重复销假")
                    actual_rb_time = rb_time_clean or rb_fields.get("xjsj") or datetime.datetime.now().strftime("%Y-%m-%d %H:%M")
                    rb_fields["xjsj"] = actual_rb_time
                    preview = {
                        "action": action,
                        "leaveId": lid,
                        "reportBackId": rb_id,
                        "returnTime": actual_rb_time,
                        "currentReportBackStatus": rb_status,
                        "currentAuditStatus": rb_audit,
                        "submitMode": "draft" if save_draft else "submit",
                    }
                    if dry_run:
                        return self.envelope(
                            dryRun=True,
                            executed=False,
                            preview=preview,
                            hint="已整理好销假信息（尚未提交）。待用户确认返校时间后传 dryRun=false 提交。",
                        )
                    subpath = "/qjgl/xsxj/xsxjmysave" if save_draft else "/qjgl/xsxj/tijiao"
                    res = self.request_raw(
                        jar,
                        ZHXG_API_PREFIX + subpath,
                        method="POST",
                        form_data=swms_encode_params(rb_fields),
                        referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/xsxj/xsxjxqForm?wid={urllib.parse.quote(rb_id)}",
                    )
                    tip = _extract_server_tip(res.text)
                    if tip and any(bad in tip for bad in ("失败", "错误", "无法销假", "必须填写")):
                        raise InvalidArgumentError(f"销假提交被拒绝：{tip}")
                    time.sleep(0.5)
                    unread, notifs = self._fetch_notifications_bundle(jar, limit=15, only_leave=True)
                    return self.envelope(
                        dryRun=False,
                        executed=True,
                        action=action,
                        leaveId=lid,
                        reportBackId=rb_id,
                        returnTime=actual_rb_time,
                        serverTip=tip or ("已保存销假草稿" if save_draft else "已提交销假申请"),
                        unreadNotificationCount=unread,
                        notifications=notifs[:5],
                    )

                # withdraw_report_back / cancel_report_back
                endpoint = "chehui" if action == "withdraw_report_back" else "chexiao"
                preview = {
                    "action": action,
                    "leaveId": lid,
                    "reportBackId": rb_id,
                    "currentAuditStatus": rb_audit,
                    "currentReportBackStatus": rb_status,
                }
                if dry_run:
                    return self.envelope(
                        dryRun=True,
                        executed=False,
                        preview=preview,
                        hint="已核对操作信息（尚未执行）。待用户确认后传 dryRun=false 执行。",
                    )
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/qjgl/xsxj/{endpoint}?wid={urllib.parse.quote(rb_id)}",
                    referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/xsxj/xsxjxqForm?wid={urllib.parse.quote(rb_id)}",
                )
                tip = _extract_server_tip(res.text)
                unread, notifs = self._fetch_notifications_bundle(jar, limit=15, only_leave=True)
                return self.envelope(
                    dryRun=False,
                    executed=True,
                    action=action,
                    leaveId=lid,
                    reportBackId=rb_id,
                    serverTip=tip or "操作请求已提交",
                    unreadNotificationCount=unread,
                    notifications=notifs[:5],
                )

            # B. 请假单自身操作（submit_draft / withdraw / cancel / delete_draft）
            form_url = f"{ZHXG_API_PREFIX}/qjgl/qjlx/qjmxmyform?wid={urllib.parse.quote(lid)}"
            res_form = self.request_raw(jar, form_url, referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist")
            parsed = parse_leave_form_html(res_form.text)
            fields = dict(parsed["fields"])
            detail = _safe_leave_summary(fields, parsed["labels"])
            xsid = fields.get("xsid") or fields.get("xh") or ""
            shzt_code = fields.get("shzt", "")
            shzt_label = detail["auditStatus"]

            if self.auth.paths.interactive_login_only and action in ("delete_draft","submit_draft") and not _match_status_filter(detail,"draft"):
                raise InvalidArgumentError("该请假单已不在草稿状态，请刷新后核对。")
            if action == "delete_draft" and (shzt_code == "99" or ("通过" in shzt_label and "不通过" not in shzt_label)):
                raise InvalidArgumentError(f"请假单 {lid} 当前状态为「{shzt_label}」，不允许删除已通过的请假记录")
            if action == "submit_draft" and shzt_code == "99":
                raise InvalidArgumentError(f"请假单 {lid} 已审批通过，无需再次提交")

            preview = {
                "action": action,
                "leaveId": lid,
                "leaveType": detail["leaveType"],
                "startTime": detail["startTime"],
                "endTime": detail["endTime"],
                "currentAuditStatus": shzt_label,
                "availableActions": parsed["availableActions"],
            }
            if self.auth.paths.interactive_login_only and action in ("submit_draft","delete_draft"):
                preview.update(reason=detail["reason"], destination=detail["destination"])
            if dry_run:
                return self.envelope(
                    dryRun=True,
                    executed=False,
                    preview=preview,
                    hint="已核对操作信息（尚未执行）。待用户确认后传 dryRun=false 执行。",
                )

            if action == "submit_draft":
                ts_check = self._post_api(
                    jar,
                    "/qjgl/qjlx/checkQjts",
                    {"qjlx": fields.get("qjlx", ""), "qjkssj": fields.get("qjkssj", ""), "qjjssj": fields.get("qjjssj", "")},
                    encode_swms=True,
                    referer=ZHXG_ORIGIN + form_url,
                )
                if isinstance(ts_check, dict) and ts_check.get("error") in ("min", "max"):
                    raise InvalidArgumentError("请假天数不符合当前请假类型上下限，无法提交")
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/qjgl/qjlx/tijiao",
                    method="POST",
                    form_data=swms_encode_params(fields),
                    referer=ZHXG_ORIGIN + form_url,
                )
            elif action in ("withdraw", "cancel"):
                endpoint = "chehui" if action == "withdraw" else "chexiao"
                q = urllib.parse.urlencode({"wid": lid, "xsid": swms_base64_encode(xsid)})
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/qjgl/qjlx/{endpoint}?{q}",
                    referer=ZHXG_ORIGIN + form_url,
                )
            else:  # delete_draft
                res = self.request_raw(
                    jar,
                    f"{ZHXG_API_PREFIX}/qjgl/qjlx/deleteqjmx",
                    method="POST",
                    form_data=swms_encode_params({"chk": lid}),
                    referer=f"{ZHXG_ORIGIN}{ZHXG_API_PREFIX}/qjgl/qjlx/myqjmxlist",
                )

            tip = _extract_server_tip(res.text)
            if tip and any(bad in tip for bad in ("失败", "错误", "不能", "无法")):
                raise InvalidArgumentError(f"智慧学工拒绝执行 {action}：{tip}")

            unread, notifs = self._fetch_notifications_bundle(jar, limit=15, only_leave=True)
            return self.envelope(
                dryRun=False,
                executed=True,
                action=action,
                leaveId=lid,
                serverTip=tip or "操作请求已提交",
                unreadNotificationCount=unread,
                notifications=notifs[:5],
            )

        return self.authenticated(run)
