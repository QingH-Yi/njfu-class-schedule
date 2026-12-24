"""教务系统只读适配器（jwxt.njfu.edu.cn）：周历、课表、成绩、考试、培养方案、选课与可信证明。"""

from __future__ import annotations

from collections import defaultdict
from html.parser import HTMLParser
import datetime
import html as htmllib
import http.cookiejar
import json
import re
import time
from typing import Any, Optional
import urllib.parse

from ..auth import JWXT_SERVICE, UiaAuthManager
from ..errors import AuthExpiredError, InvalidArgumentError, NjfuError, SchemaChangedError
from ..http_client import HttpResponse
from .base import CampusAdapter
from .. import jwxt_pacing
from .academic_layui import check_result_status, declared_params, declared_request, paginated, serve_table

JWXT_ORIGIN = "https://jwxt.njfu.edu.cn"
JWXT_DOMAIN = "jwxt.njfu.edu.cn"
JWXT_DEFAULT_PREFIX = "/jsxsd"
DEFAULT_KBJCMSID = "933E103D1CA84D64A71CE6FC60BFE57B"

DEFAULT_REL_ROUTES = {
    "main": "/framework/xsMainV.jsp",
    "calendar": "/jxzl/jxzl_query",
    "schedule": "/xskb/xskb_list.do",
    "class_schedule_query": "/kbcx/kbxx_xzb",
    "class_schedule": "/kbcx/kbxx_xzb_ifr",
    "teacher_schedule_query": "/kbcx/kbxx_teacher",
    "teacher_schedule": "/kbcx/kbxx_teacher_ifr",
    "course_schedule_query": "/kbcx/kbxx_kc",
    "course_schedule": "/kbcx/kbxx_kc_ifr",
    "classrooms_query": "/kbcx/kbxx_classroom",
    "classrooms": "/kbcx/kbxx_classroom_ifr",
    "grades_query": "/kscj/cjcx_query",
    "grades_list": "/kscj/cjcx_list",
    "level_exams": "/kscj/djkscj_list",
    "grade_recognition": "/kscj/cjrd_list",
    "policy_grades_query": "/gsglxsyzc/tmgl_fzysjf",
    "policy_grades_list": "/gsglxsyzc/tmgl_fzysjfList",
    "bonus_points": "/gsgl/tmgl_fzysjf",
    "exams_query": "/xsks/xsksap_query",
    "exams_sessions": "/xsks/xsksap_ksmc",
    "exams_list": "/xsks/xsksap_list",
    "profile": "/grxx/xsxx",
    "plan_query": "/pyfa/pyfazd_query",
    "plan_list": "/pyfa/pyfa_query",
    "plan_completion": "/pyfa/topyfamx",
    "plan_progress": "/pyfa/pyfajc_query",
    "preselect_query": "/xkgl/xsyxcx",
    "preselect_list": "/xkgl/loadYxxkList",
    "selected_query": "/xkgl/xsxkjgcx",
    "selected_list": "/xkgl/loadXsxkjgList",
    "cert_types": "/kxzm/kxzm_manage",
    "cert_history": "/kxzm/kxzm_generationsView",
}

CAMPUS_MAP = {
    "": ("1", "本部"),
    "1": ("1", "本部"),
    "本部": ("1", "本部"),
    "新庄": ("1", "本部"),
    "2": ("2", "汤山校区"),
    "汤山": ("2", "汤山校区"),
    "汤山校区": ("2", "汤山校区"),
    "3": ("3", "淮安校区"),
    "淮安": ("3", "淮安校区"),
    "淮安校区": ("3", "淮安校区"),
    "5D80F90DBBD64C1E8A95AD0B8FAE290C": ("5D80F90DBBD64C1E8A95AD0B8FAE290C", "白马校区"),
    "白马": ("5D80F90DBBD64C1E8A95AD0B8FAE290C", "白马校区"),
    "白马校区": ("5D80F90DBBD64C1E8A95AD0B8FAE290C", "白马校区"),
}

TERM_TYPE_MAP = {
    "": "",
    "期初": "1",
    "1": "1",
    "期中": "2",
    "2": "2",
    "期末": "3",
    "3": "3",
}

FORBIDDEN_PAGE_KEYWORDS = (
    "xk/", "xsxk", "tuik", "txk", "退课", "选课",
    "xspj", "pj_", "jxpj", "评教",
    "xgmm", "xggrxx", "grsz_xg", "_opt", "exit", "generation",
    "password", "pwd", "modify", "update", "save", "delete", "del",
    "remove", "submit", "insert", "edit", "apply", "cancel", "confirm", "drop", "logout",
)

_UNAUTH_PAT = re.compile(
    r"uia\.njfu\.edu\.cn/authserver/login|Logon\.do\?method=logout|"
    r"用户没有登录|请先登录系统|type=[\"']password[\"']|请重新登录",
    re.I,
)
_FEATURE_CLOSED_PAT = re.compile(r"系统功能暂未开放|功能暂未开放|不在开放时间|暂未开启|尚未开放", re.I)

MASK_KEYS = (
    "身份证", "证件号", "考生号", "入学考号", "准考证",
    "电话", "手机", "联系", "邮箱", "email",
    "家庭地址", "住址", "通讯地址", "银行卡", "一卡通号",
)

WEEKDAYS = ("一", "二", "三", "四", "五", "六", "日")
DEFAULT_BIG_PERIODS = ["01-02", "03-04", "05-06", "07-08", "09-11"]
CLASSROOM_SLOTS = ["0102", "0304", "0506", "0708", "091011"]
EMPTY_TABLE_HINTS = ("未查询到数据", "暂无数据", "没有符合条件", "暂无考试", "无记录", "没有数据", "没有查询到")
_CONFIRMED_EMPTY_CELL = re.compile(
    r"(?:(?:未查询到|没有查询到|未查到|没有|暂无|无)(?:任何|符合条件的?|相关的?|符合查询条件的?)?"
    r"(?:数据|记录|考试(?:安排)?|选课结果|选课记录)|没有查询到|共0条(?:记录|数据)?)[。.!！…]*"
)


class _ExamSelects(HTMLParser):
    """Read the school's selected term and, when present, server-rendered batch options."""
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.fields = {}
        self.field = self.option = None

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "select":
            self.field = (a.get("name") or a.get("id") or "").lower()
            self.fields.setdefault(self.field, [])
            self.option = None
        elif tag == "input" and (a.get("type") or "").lower() == "hidden" and a.get("name") == "xnxqid":
            value = (a.get("value") or "").strip()
            if re.fullmatch(r"\d{4}-\d{4}-[123]", value):
                self.fields.setdefault("hidden_term",[]).append([value,"",True])
        elif tag == "option" and self.field:
            self.option = [a.get("value") or "", "", "selected" in a]
            self.fields[self.field].append(self.option)

    def handle_data(self, data):
        if self.option is not None:
            self.option[1] += data

    def handle_endtag(self, tag):
        if tag == "option":
            self.option = None
        elif tag == "select":
            self.field = self.option = None


def parse_exam_sessions(raw):
    try:
        payload = json.loads(raw.lstrip("\ufeff").strip())
    except (ValueError, TypeError):
        payload = None
    expected_count = None
    if isinstance(payload, dict):
        # Some gateways respond HTTP 200 with an error envelope and an empty rows array.
        # Never discard the status by unwrapping that array first.
        check_result_status(payload,"exam_schema")
        if "code" in payload and str(payload["code"]).strip().lower() not in ("0","200","ok","success"):
            raise SchemaChangedError("考试批次响应没有已知的成功状态",kind="exam_schema",system="jwxt")
        if "count" in payload:
            if not re.fullmatch(r"\d{1,6}",str(payload["count"])):
                raise SchemaChangedError("考试批次数量无法核实",kind="exam_schema",system="jwxt")
            expected_count = int(payload["count"])
        for key in ("data", "rows", "items"):
            if isinstance(payload.get(key), list):
                payload = payload[key]
                break
    if not isinstance(payload, list):
        raise SchemaChangedError("考试批次并非可识别的列表", kind="exam_schema", system="jwxt")
    sessions = {}
    placeholders = 0
    for row in payload:
        if not isinstance(row, dict):
            raise SchemaChangedError("考试批次记录无法识别", kind="exam_schema", system="jwxt")
        row = {k.lower(): v for k,v in row.items()}
        key = next((k for k in ("kw0401id", "id", "value") if k in row), None)
        batch = row.get(key)
        label = next((row[k] for k in ("ksmc", "name", "text", "label") if isinstance(row.get(k), str)), "")
        if batch == "" and label.strip() in ("", "请选择", "全部"):
            placeholders += 1
            continue
        if isinstance(batch, bool) or not isinstance(batch, (str, int)) or not str(batch).strip():
            raise SchemaChangedError("考试批次编号缺失", kind="exam_schema", system="jwxt")
        sessions[str(batch)] = {"id": str(batch), "name": label.strip()}
    if expected_count is not None and expected_count not in (len(sessions), len(sessions)+placeholders):
        raise SchemaChangedError("批次列表与教务报数不一致，未发布残缺列表",kind="exam_schema",system="jwxt")
    return list(sessions.values())


class _AcademicTables(HTMLParser):
    """Collect separate (possibly nested) result tables; headers may use td or th."""
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.tables, self.stack = [], []
        self.in_footer = 0

    def handle_starttag(self, tag, attrs):
        if tag == "tfoot":
            self.in_footer += 1
        if self.in_footer:
            return
        if tag == "table":
            rows = []
            attrs = dict(attrs)
            self.tables.append((rows, "data-url" in attrs or "lay-data" in attrs, attrs.get("id") == "dataList"))
            self.stack.append([rows, None, None])
        elif self.stack:
            current = self.stack[-1]
            if tag == "tr":
                current[1], current[2] = [], None
                current[0].append(current[1])
            elif tag in ("td", "th") and current[1] is not None:
                current[2] = []
                a = dict(attrs)
                def span(key):
                    value = a.get(key) or "1"
                    return max(1, int(value)) if re.fullmatch(r"\d{1,2}", value) else 1
                current[1].append((current[2], span("rowspan"), span("colspan"), tag))
            elif tag == "br" and current[2] is not None:
                current[2].append(" ")

    def handle_endtag(self, tag):
        if self.in_footer:
            if tag == "tfoot":
                self.in_footer -= 1
            return
        if self.stack:
            if tag == "table":
                self.stack.pop()
            elif tag == "tr":
                self.stack[-1][1:] = [None, None]
            elif tag in ("td","th"):
                self.stack[-1][2] = None

    def handle_data(self, data):
        if self.in_footer:
            return
        if self.stack and self.stack[-1][2] is not None:
            self.stack[-1][2].append(data)


def _academic_grid(raw):
    """Align merged cells before comparing row widths. Keep one-cell status rows intact."""
    carry = {}
    rows = []
    for index, cells in enumerate(raw):
        if not carry and len(cells) == 1:
            rows.append([" ".join("".join(cells[0][0]).split())])
            continue
        row = []
        def append_previous():
            while len(row) in carry:
                col = len(row)
                end, value = carry[col]
                row.append(value)
                if end <= index:
                    del carry[col]
        for parts, height, width, tag in cells:
            append_previous()
            value = " ".join("".join(parts).split())
            if height > 1:
                for col in range(len(row),len(row)+width):
                    carry[col] = (index+height-1, value)
            row.extend([value] + [""]*(width-1))
        append_previous()
        # For a two-level header use the leaf labels and inherited row-spanning labels.
        if rows and cells and all(cell[3]=="th" for cell in cells) and any(c[1]>1 for c in raw[index-1]):
            rows.pop()
        rows.append(row)
    return rows


def _academic_heading(value):
    text = re.sub(r"[\s\u200b\ufeff▲▼↑↓◆*＊]", "", value)
    if re.fullmatch(r"课程名(?:称)?[(（\[【/](?:课程)?(?:编号|代码|号)[)）\]】]?|"
                    r"(?:[(（\[【]课程(?:编号|代码|号)[)）\]】]|课程(?:编号|代码|号)[/、])课程名(?:称)?", text):
        return "课程名称"
    return {"课程代码":"课程编号", "课程号":"课程编号", "考室":"考场", "选课结果":"选课状态", "审核状态":"选课状态",
            "任课老师":"任课教师","上课老师":"授课教师","授课老师":"授课教师"}.get(text, text)


def _selection_fragment(form, fragment):
    """A rows-only AJAX response needs exactly one compatible parent header."""
    if not re.fullmatch(r"(?is)\s*(?:<tbody\b[^>]*>\s*)?<tr\b.*</tr>\s*(?:</tbody>\s*)?",fragment):
        return None
    parent = _AcademicTables()
    parent.feed(form)
    candidates = []
    for raw, _, _ in parent.tables:
        for cells in raw:
            cols = [_academic_heading("".join(parts)) for parts,_,_,_ in cells]
            if (all(tag=="th" and h==w==1 for _,h,w,tag in cells)
                    and any(k in cols for k in ("课程名称","课程名","课程"))
                    and any(k in cols for k in ("学分","课程编号","选课状态","上课时间","教学班","授课教师"))):
                candidates.append(cells)
    if len(candidates) != 1:
        return None
    body = _AcademicTables()
    body.feed("<table>"+fragment+"</table>")
    if len(body.tables) != 1:
        return None
    return [candidates[0]] + body.tables[0][0]


def parse_academic_table(page, *, exams, form=""):
    parser = _AcademicTables()
    clean = re.sub(r"(?is)<(script|style|noscript)\b[^>]*>.*?</\1>", "", page)
    parser.feed(clean)
    if not exams and not parser.tables and form:
        joined = _selection_fragment(form,clean)
        if joined:
            parser.tables.append((joined,False,True))
    code = "exam_table" if exams else "selection_rows"
    confirmed_empty = None
    static_header = False
    for raw, dynamic, legacy in parser.tables:
        rows = _academic_grid(raw)
        for i, candidate in enumerate(rows):
            cols = [_academic_heading(v) for v in candidate]
            name = next((j for j,c in enumerate(cols) if re.fullmatch(
                r"(?:考试|开课|选课)?(?:课程名(?:称)?|科目(?:名称)?)|课程|考试课程|科目名", c)), None)
            if name is None and exams and "考试名称" in cols:
                name = cols.index("考试名称")
            detail = any(re.search(r"考试时间|考试日期|起止时间|考试地点|考试场地|考场|考室|座位|考试批次|考试场次", c)
                         if exams else re.search(r"学分|学时|课程编号|课程代码|课序号|选课|教师|上课|开课|课程性质|课程类别|教学班", c)
                         for j,c in enumerate(cols) if j != name)
            if name is None or not detail:
                continue
            items = []
            empty_row = False
            for index, row in enumerate(rows[i+1:],i+1):
                if not any(row) or [_academic_heading(v) for v in row] == cols:
                    continue
                populated = [v for v in row if v.strip()]
                if not exams and items and index == len(rows)-1 and len(populated)==1:
                    total = re.fullmatch(r"(?:合计|共|总计)[:：]?(\d{1,4})(?:门(?:课程)?|条(?:记录)?)(?:[,，、]?(?:共计|共)?\d+(?:\.\d+)?学分)?[。.]?",
                                         re.sub(r"\s+","",populated[0]))
                    if total and int(total[1]) == len(items):
                        continue
                if len(populated)==1 and _CONFIRMED_EMPTY_CELL.fullmatch(re.sub(r"\s+","",populated[0])):
                    empty_row = True
                    continue
                if len(row)>len(cols) and not any(row[len(cols):]):
                    row = row[:len(cols)]
                if len(row)<len(cols) and all(c in ("","操作","备注","打印") for c in cols[len(row):]):
                    row += [""]*(len(cols)-len(row))
                if len(row) != len(cols):
                    raise SchemaChangedError("结果行与表头不一致", kind=code, system="jwxt")
                # The live selection table can contain a structurally blank row
                # whose only cell is the next sequential serial number. It has no
                # course or other record data to project, so treating it as a
                # malformed course would discard every valid sibling row.
                if (not exams and name > 0 and cols and cols[0] in ("序号", "编号")
                        and re.fullmatch(r"\d{1,3}", row[0].strip())
                        and all(not value.strip() for j, value in enumerate(row) if j != 0)):
                    continue
                if not row[name].strip():
                    raise SchemaChangedError("记录没有课程名，未发布不完整结果",kind=code,system="jwxt")
                item = dict(zip(cols, row))
                # The Android report uses the same normalized identity for the HTML/JSON
                # variants; headings such as plain '课程' used to be discarded in projection.
                if cols[name] not in ("课程名称", "课程名", "考试名称", "科目"):
                    item["课程名称"] = item.pop(cols[name])
                items.append(item)
            if items:
                return cols, items
            # An HTML heading or an unhydrated widget is not an empty result.
            # A layout/print header often precedes the actual table, so keep looking.
            if empty_row and not dynamic:
                confirmed_empty = cols
            elif not dynamic and (not exams or legacy or len(cols) >= 4):
                static_header = True
    if confirmed_empty is not None:
        return confirmed_empty, []
    if static_header:
        # 2.15.5 accepted these as proven zero. 2.15.6 aborted the entire semester.
        # Preserve uncertainty without losing valid sibling batches or a good cache.
        raise SchemaChangedError("结果表只有表头", kind="exam_header" if exams else "selection_header", system="jwxt")
    if not exams:
        if any(dynamic for _,dynamic,_ in parser.tables) or re.search(r"(?i)<(?:iframe|frame)\b|table\s*\.\s*render\s*\(|layui-table-view",page):
            code = "selection_dynamic"
        elif parser.tables:
            code = "selection_columns"
        elif re.search(r"(?i)<tr\b",clean):
            code = "selection_rows"
        else:
            code = "selection_no_table"
    raise SchemaChangedError("未识别到预期结果表", kind=code, system="jwxt")


def jwxt_text(response):
    """Legacy JWXT also serves Chinese HTML as GBK/GB2312; keep API JSON UTF-8."""
    body = response.body
    if body.startswith(b"\xef\xbb\xbf"):
        return body.decode("utf-8-sig", "replace")
    http = next((v for k, v in response.headers.items() if k.lower() == "content-type"), "")
    probe = http + " " + body[:2048].decode("ascii", "ignore")
    for label in re.findall(r'''charset\s*=\s*["']?([\w.-]+)''', probe, re.I):
        enc = label.lower()
        if enc in ("gbk", "gb2312", "gb18030", "utf-8", "utf8"):
            try:
                return body.decode("gb18030" if enc.startswith("gb") else "utf-8")
            except UnicodeError:
                pass
    for enc in ("utf-8", "gb18030"):
        try:
            return body.decode(enc)
        except UnicodeError:
            pass
    return response.text


def strip_tags(raw: str) -> str:
    cleaned = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", " ", raw or "")
    cleaned = re.sub(r"<[^>]+>", "", cleaned)
    return htmllib.unescape(cleaned).replace("\xa0", " ").strip()


def clean_cell(raw: str) -> str:
    return re.sub(r"\s+", " ", strip_tags(raw)).strip()


def mask_sensitive(profile: dict[str, str]) -> dict[str, str]:
    """对身份证、手机、邮箱、住址等敏感字段做标准脱敏（如 138****8000）。"""
    out: dict[str, str] = {}
    for k, v in profile.items():
        if any(mk.lower() in k.lower() for mk in MASK_KEYS) and len(v) > 4:
            if len(v) >= 11:
                out[k] = v[:3] + "*" * (len(v) - 7) + v[-4:]
            elif len(v) > 6:
                out[k] = v[:2] + "*" * (len(v) - 4) + v[-2:]
            else:
                out[k] = v[:2] + "*" * (len(v) - 2)
        else:
            out[k] = v
    return out


def parse_weeks(text: str) -> list[int]:
    """解析周次字符串：支持 '6(周)'、'1-16(周)'、'1-15(单周)'、'2-16(双周)'、'1-5,7-10,12-14(周)'。"""
    weeks: set[int] = set()
    for chunk, kind in re.findall(r"([\d,\-\s]+)\s*\(\s*(单周|双周|周)\s*\)", text or ""):
        for part in chunk.split(","):
            part = part.strip()
            if "-" in part:
                a_s, b_s = part.split("-", 1)
                if a_s.strip().isdigit() and b_s.strip().isdigit():
                    a, b = int(a_s.strip()), int(b_s.strip())
                    if a <= b <= 40:
                        for w in range(a, b + 1):
                            if kind == "单周" and w % 2 == 0:
                                continue
                            if kind == "双周" and w % 2 == 1:
                                continue
                            weeks.add(w)
            elif part.isdigit():
                w = int(part)
                if 1 <= w <= 40:
                    weeks.add(w)
    return sorted(weeks)


def parse_exact_period(week_raw: str) -> Optional[str]:
    """从强智周次节次串（如 '1-16(周)[01-02-03节]'）提取精确节次（如 '01-03'）。"""
    m = re.search(r"\[([\d\-\s]+)节\]", week_raw or "")
    if not m:
        return None
    nums = [int(x) for x in re.findall(r"\d+", m.group(1))]
    if not nums:
        return None
    return f"{nums[0]:02d}-{nums[-1]:02d}"


def _extract_period_label_from_row(tr_html: str, fallback: str) -> str:
    ths = re.findall(r"<th[^>]*>(.*?)</th>", tr_html, re.S | re.I)
    if not ths:
        return fallback
    head = clean_cell(ths[0])
    m_range = re.search(r"(\d{1,2})\s*[-~～]\s*(\d{1,2})", head)
    if m_range:
        return f"{int(m_range.group(1)):02d}-{int(m_range.group(2)):02d}"
    m_digits = re.findall(r"\b(\d{2})\b", head)
    if len(m_digits) >= 2:
        return f"{int(m_digits[0]):02d}-{int(m_digits[-1]):02d}"
    return fallback


def _extract_kbcontent_blocks(cell_html: str) -> list[str]:
    """按 div 深度精确提取 class="kbcontent" 完整内容（移除内嵌 item-box 二维码占位块）。"""
    cleaned = re.sub(r"(?is)<div[^>]*class=['\"][^'\"]*\bitem-box\b[^'\"]*['\"][^>]*>.*?</div>", "", cell_html or "")
    blocks: list[str] = []
    pos = 0
    open_pat = re.compile(r'<div[^>]*class=["\'][^"\']*\bkbcontent\b[^"\']*["\'][^>]*>', re.I)
    tag_pat = re.compile(r"<(/?)div\b[^>]*>", re.I)
    while True:
        m = open_pat.search(cleaned, pos)
        if not m:
            break
        start = m.end()
        depth = 1
        cur = start
        end = -1
        for tm in tag_pat.finditer(cleaned, start):
            if tm.group(1) == "/":
                depth -= 1
                if depth == 0:
                    end = tm.start()
                    cur = tm.end()
                    break
            else:
                depth += 1
        if end != -1:
            blocks.append(cleaned[start:end])
            pos = cur
        else:
            break
    return blocks


def _parse_schedule_cell(cell_html: str) -> list[dict[str, Any]]:
    courses: list[dict[str, Any]] = []
    for block in _extract_kbcontent_blocks(cell_html):
        for piece in re.split(r"-{5,}", block):
            piece = re.sub(r"^\s*(?:<br\s*/?>\s*)+", "", piece, flags=re.I).strip()
            if not piece:
                continue
            teachers = re.findall(r'title=[\'"](?:老师|教师)[\'"][^>]*>([^<]*)<', piece)
            weeks_raw = re.findall(r'title=[\'"]周次(?:\(节次\))?[\'"][^>]*>([^<]*)<', piece)
            rooms = re.findall(r'title=[\'"]教室[\'"][^>]*>([^<]*)<', piece)

            # 兼容首行课名 + 次行课程子项（如「体育(5)」后紧跟「(羽毛球1)」）
            br_parts = [strip_tags(seg) for seg in re.split(r"<br\s*/?>", piece, flags=re.I)]
            br_parts = [p for p in br_parts if p]
            if not br_parts:
                continue
            course_name = br_parts[0]
            # 若第二段是纯括号子项名（如 (羽毛球1)）且不是教师/周次/教室，拼入课名
            if len(br_parts) >= 2 and re.match(r"^[（(][^）)]+[）)]$", br_parts[1]):
                course_name = f"{course_name} {br_parts[1]}"

            wraw = strip_tags(weeks_raw[0]) if weeks_raw else ""
            courses.append(
                {
                    "courseName": course_name,
                    "teacherName": ",".join(t for t in (strip_tags(x) for x in teachers) if t),
                    "classWeek": parse_weeks(wraw),
                    "weekRaw": wraw,
                    "exactPeriod": parse_exact_period(wraw),
                    "classroom": strip_tags(rooms[0]) if rooms else "",
                }
            )
    return courses


def parse_schedule_html(html_text: str) -> list[dict[str, Any]]:
    """解析强智学期理论课表 HTML；优先采用 [01-02-03节] 精确节次并去重合并。"""
    tables = re.findall(r"<table[^>]*>(.*?)</table>", html_text, re.S | re.I)
    grid = next((t for t in tables if "星期一" in t and "kbcontent" in t), None)
    if grid is None:
        raise SchemaChangedError("教务课表页面缺少预期网格（未找到含「星期一」与 kbcontent 的 table）", system="jwxt")

    data_rows: list[tuple[str, list[str]]] = []
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", grid, re.S | re.I):
        ths = re.findall(r"<th[^>]*>(.*?)</th>", tr, re.S | re.I)
        if ths and "星期一" in strip_tags(" ".join(ths)):
            continue
        tds = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if len(tds) >= 7:
            idx = len(data_rows)
            fallback = DEFAULT_BIG_PERIODS[idx] if idx < len(DEFAULT_BIG_PERIODS) else f"{idx * 2 + 1:02d}-{idx * 2 + 2:02d}"
            period_label = _extract_period_label_from_row(tr, fallback)
            data_rows.append((period_label, tds[:7]))

    if not data_rows:
        raise SchemaChangedError("教务课表网格存在但未解析到任何节次行", system="jwxt")

    exact_seen: set[tuple[Any, ...]] = set()
    exact_items: list[dict[str, Any]] = []
    fallback_grouped: dict[tuple[Any, ...], list[tuple[int, str]]] = defaultdict(list)
    fallback_week_raw: dict[tuple[Any, ...], str] = {}

    for row_idx, (period_label, cells) in enumerate(data_rows):
        for day_idx, cell in enumerate(cells):
            weekday = day_idx + 1
            for c in _parse_schedule_cell(cell):
                exact_p = c.get("exactPeriod")
                if exact_p:
                    dedup_key = (
                        c["courseName"],
                        weekday,
                        exact_p,
                        c["classroom"],
                        tuple(c["classWeek"]),
                        c["teacherName"],
                    )
                    if dedup_key in exact_seen:
                        continue
                    exact_seen.add(dedup_key)
                    exact_items.append(
                        {
                            "courseName": c["courseName"],
                            "weekday": weekday,
                            "classPeriod": exact_p,
                            "classWeek": c["classWeek"],
                            "weekRaw": c["weekRaw"],
                            "classroom": c["classroom"],
                            "teacherName": c["teacherName"],
                            "source": "jwxt",
                        }
                    )
                else:
                    key = (
                        c["courseName"],
                        weekday,
                        c["classroom"],
                        tuple(c["classWeek"]),
                        c["teacherName"],
                    )
                    fallback_grouped[key].append((row_idx, period_label))
                    if c.get("weekRaw") and key not in fallback_week_raw:
                        fallback_week_raw[key] = c["weekRaw"]

    merged = list(exact_items)
    for (course, weekday, room, weeks_tuple, teacher), slots in fallback_grouped.items():
        uniq = sorted(set(slots), key=lambda x: x[0])
        runs: list[list[tuple[int, str]]] = [[uniq[0]]]
        for pair in uniq[1:]:
            if pair[0] == runs[-1][-1][0] + 1:
                runs[-1].append(pair)
            else:
                runs.append([pair])
        for run in runs:
            start_p = run[0][1].split("-", 1)[0]
            end_p = run[-1][1].split("-", 1)[-1]
            merged.append(
                {
                    "courseName": course,
                    "weekday": weekday,
                    "classPeriod": f"{start_p}-{end_p}",
                    "classWeek": list(weeks_tuple),
                    "weekRaw": fallback_week_raw.get((course, weekday, room, weeks_tuple, teacher), ""),
                    "classroom": room,
                    "teacherName": teacher,
                    "source": "jwxt",
                }
            )
    merged.sort(key=lambda x: (x["weekday"], x["classPeriod"], x["courseName"]))
    return merged


def parse_datalist_table(html_text: str, table_id: Optional[str] = "dataList") -> tuple[list[str], list[dict[str, str]]]:
    """解析强智标准列表 table（按 table_id 或首个带 <th> 表头的列表 table）。"""
    inner: Optional[str] = None
    if table_id:
        m = re.search(rf'<table[^>]*id=["\']{re.escape(table_id)}["\'][^>]*>(.*?)</table>', html_text, re.S | re.I)
        if m:
            inner = m.group(1)
    if inner is None:
        # 兼容部分页面（如成绩认定、预选查询、选课结果、形势与政策、可信证明）未给 table 加 id="dataList"
        for m in re.finditer(r"<table[^>]*>(.*?)</table>", html_text, re.S | re.I):
            if "<th" in m.group(1).lower():
                inner = m.group(1)
                break
    if inner is None:
        raise SchemaChangedError(f"教务列表页结构变化：未找到预期数据表（{table_id or 'table'}）", system="jwxt")

    headers: list[str] = []
    items: list[dict[str, str]] = []
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", inner, re.S | re.I):
        ths = re.findall(r"<th[^>]*>(.*?)</th>", tr, re.S | re.I)
        if ths:
            headers = [clean_cell(x) for x in ths]
            continue
        tds = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if not tds:
            continue
        cells = [clean_cell(x) for x in tds]
        if not any(cells):
            continue
        if len(cells) == 1 and any(k in cells[0] for k in EMPTY_TABLE_HINTS):
            continue
        rec: dict[str, str] = {}
        for i, val in enumerate(cells):
            key = headers[i] if i < len(headers) and headers[i] else f"col{i}"
            rec[key] = val
        items.append(rec)
    return headers, items


def parse_profile_html(html_text: str) -> dict[str, str]:
    m = re.search(r'<table[^>]*id=["\']xjkpTable["\'][^>]*>(.*?)</table>', html_text, re.S | re.I)
    if not m:
        raise SchemaChangedError("学籍卡片页面结构变化：未找到 table#xjkpTable", system="jwxt")
    out: dict[str, str] = {}
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", m.group(1), re.S | re.I):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if len(cells) < 2:
            continue
        pending: Optional[str] = None
        for raw in cells:
            is_val = raw.lstrip().startswith("&nbsp;") or raw.lstrip().startswith("\xa0")
            txt = clean_cell(raw)
            if is_val:
                if pending and txt:
                    out[pending] = txt
                pending = None
            else:
                if re.match(r"^[^：:]{1,10}[：:]", txt):
                    k, v = re.split(r"[：:]", txt, maxsplit=1)
                    if v.strip():
                        out[k.strip()] = v.strip()
                    else:
                        pending = k.strip()
                elif txt and len(txt) <= 10:
                    pending = txt
                else:
                    pending = None
    if not out:
        raise SchemaChangedError("学籍卡片 #xjkpTable 存在但未提取到任何字段", system="jwxt")
    return mask_sensitive(out)


def parse_modules_html(html_text: str, prefix: str = JWXT_DEFAULT_PREFIX) -> list[dict[str, str]]:
    out: list[dict[str, str]] = []
    seen: set[str] = set()

    def _add(name: str, raw_path: str, group: str = "") -> None:
        p = htmllib.unescape(raw_path or "").strip()
        if not p.startswith("/") or p.startswith("//"):
            return
        if any(skip in p.lower() for skip in ("logout", "javascript:", "main.jsp", "xsmainv.jsp", "exit")):
            return
        if prefix and not p.startswith(prefix + "/"):
            p = prefix + p
        clean_name = clean_cell(name)
        if not clean_name or p in seen:
            return
        seen.add(p)
        item = {"name": clean_name, "path": p}
        if group:
            item["group"] = group
        out.append(item)

    for name, group, raw_path in re.findall(
        r"checkPerson\s*\(\s*this\s*,\s*['\"]([^'\"]+)['\"]\s*,\s*['\"]([^'\"]*)['\"]\s*,\s*['\"][^'\"]*['\"]\s*,\s*['\"]([^'\"]+)['\"]",
        html_text or "",
        re.I,
    ):
        _add(name, raw_path, group)

    for raw_path, label in re.findall(r'data-url=["\']([^"\']+)["\'][^>]*>(.*?)</', html_text or "", re.S | re.I):
        _add(label, raw_path)

    for href, label in re.findall(r'<a[^>]*href=["\']([^"\']+)["\'][^>]*>(.*?)</a>', html_text or "", re.S | re.I):
        _add(label, href)

    return out


def parse_timetable_grid(html_text: str, *, entity_label: str = "实体") -> list[dict[str, Any]]:
    """统一解析强智 36/37 列全校课表网格（教室 / 班级 / 教师 / 课程）。

    列结构：
      Col 0: 实体名（教室名 / 班级号 / 教师名 / 课程名）
      Col 1..35: 7 天 × 5 大节（0102/0304/0506/0708/091011）
      Col 36 (可选): 备注（如整周实践课、课程设计）
    """
    entities: list[dict[str, Any]] = []
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", html_text, re.S | re.I):
        cells = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if len(cells) not in (36, 37, 43, 44):
            continue
        name = clean_cell(cells[0])
        if not name or "\\" in name or name.startswith(("教室", "班级", "教师", "课程")):
            continue
        has_remark = len(cells) in (37, 44)
        grid_cells = cells[1:-1] if has_remark else cells[1:]
        remark = clean_cell(cells[-1]) if has_remark else ""
        slots_per_day = len(grid_cells) // 7
        slot_names = CLASSROOM_SLOTS if slots_per_day == 5 else [f"S{i + 1}" for i in range(slots_per_day)]

        busy: list[dict[str, Any]] = []
        for i, cell in enumerate(grid_cells):
            txt = clean_cell(cell)
            if not txt:
                continue
            day = i // slots_per_day + 1
            slot = slot_names[i % slots_per_day]
            busy.append({"day": day, "weekday": f"周{WEEKDAYS[day - 1]}", "slot": slot, "content": txt})

        rec: dict[str, Any] = {
            "name": name,
            "slotsPerDay": slots_per_day,
            "freeSlots": len(grid_cells) - len(busy),
            "busy": busy,
        }
        if remark:
            rec["remark"] = remark
        entities.append(rec)

    if not entities:
        # 检查是否是空查询结果（仅含表头行）
        if any(k in html_text for k in ("\\节次", "星期一", "kbtable", "dataList")):
            return []
        raise SchemaChangedError(f"{entity_label}课表页未解析到有效网格", system="jwxt")
    return entities


def parse_classroom_grid(html_text: str) -> list[dict[str, Any]]:
    rows = parse_timetable_grid(html_text, entity_label="教室")
    if not rows:
        raise SchemaChangedError("教室占用页未解析到有效网格（预期每行 36 或 43 列）", system="jwxt")
    return [
        {
            "classroom": r["name"],
            "slotsPerDay": r["slotsPerDay"],
            "freeSlots": r["freeSlots"],
            "busy": [{"day": b["day"], "slot": b["slot"], "course": b["content"]} for b in r["busy"]],
        }
        for r in rows
    ]


def parse_calendar_html(html_text: str, *, today: Optional[datetime.date] = None) -> dict[str, Any]:
    """解析教学周历（/jsxsd/jxzl/jxzl_query），提取精确 ISO 日期与当前教学周。"""
    m = re.search(r'<table[^>]*id=["\']kbtable["\'][^>]*>(.*?)</table>', html_text, re.S | re.I)
    if not m:
        raise SchemaChangedError("教学周历页面缺少 table#kbtable", system="jwxt")

    sel_m = re.search(r'<option[^>]*selected[^>]*>(.*?)</option>', html_text, re.I | re.S)
    semester = clean_cell(sel_m.group(1)) if sel_m else ""

    weeks: list[dict[str, Any]] = []
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", m.group(1), re.S | re.I):
        tds = re.findall(r"<td([^>]*)>(.*?)</td>", tr, re.S | re.I)
        if len(tds) < 8:
            continue
        wk_str = clean_cell(tds[0][1])
        if not wk_str.isdigit():
            continue
        wk_num = int(wk_str)
        dates: list[str] = []
        for attrs, _ in tds[1:8]:
            tm = re.search(r"title=['\"](\d{4})年(\d{2})月(\d{2})['\"]", attrs)
            if tm:
                dates.append(f"{tm.group(1)}-{tm.group(2)}-{tm.group(3)}")
        remark = clean_cell(tds[8][1]) if len(tds) >= 9 else ""
        if dates:
            entry: dict[str, Any] = {"week": wk_num, "startDate": dates[0], "endDate": dates[-1]}
            if remark:
                entry["remark"] = remark
            weeks.append(entry)

    if not weeks:
        raise SchemaChangedError("教学周历未解析到有效周次与日期", system="jwxt")

    ref_date = today or datetime.date.today()
    ref_iso = ref_date.isoformat()
    current_week: Optional[int] = None
    for w in weeks:
        if w["startDate"] <= ref_iso <= w["endDate"]:
            current_week = w["week"]
            break

    return {
        "semester": semester,
        "termStartDate": weeks[0]["startDate"],
        "termEndDate": weeks[-1]["endDate"],
        "totalWeeks": len(weeks),
        "today": ref_iso,
        "currentWeek": current_week,
        "weeks": weeks,
    }


def parse_plan_completion_html(html_text: str) -> dict[str, Any]:
    """解析培养方案及完成情况（/jsxsd/pyfa/topyfamx）：按课程体系提取应修/已修与明细。"""
    m = re.search(r'<table[^>]*id=["\']dataList["\'][^>]*>(.*?)</table>', html_text, re.S | re.I)
    if not m:
        raise SchemaChangedError("培养方案及完成情况页缺少 table#dataList", system="jwxt")

    title_m = re.search(r"<(?:h\d|div|p|td)[^>]*>([^<]*培养方案[^<]*教学计划[^<]*)</", html_text, re.I)
    plan_title = clean_cell(title_m.group(1)) if title_m else ""

    categories: list[dict[str, Any]] = []
    current_cat: Optional[dict[str, Any]] = None
    cat_summary_re = re.compile(r"^(.*?)\s*\(\s*应修\s*([\d.]+)\s*/\s*已修\s*([\d.]+)\s*\)")

    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", m.group(1), re.S | re.I):
        tds = [clean_cell(x) for x in re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)]
        if len(tds) < 6:
            continue

        # 检测首列是否是新课程体系汇总（rowspan 首行，通常 10+ 列）
        offset = 0
        cm = cat_summary_re.match(tds[0])
        if cm:
            current_cat = {
                "category": cm.group(1).strip(),
                "requiredCredits": float(cm.group(2)),
                "earnedCredits": float(cm.group(3)),
                "courses": [],
            }
            categories.append(current_cat)
            offset = 1

        # 剩余列定位：选课组(可空)、课程编号、课程名称、完成情况、课程性质、课程属性、学分、讲课学时...
        rest = tds[offset:]
        # 找到课程编号列（一般为 6-10 位字母数字，如 2201003 / S0801184）
        code_idx = -1
        for i in range(min(3, len(rest))):
            if re.match(r"^[A-Za-z0-9]{5,12}$", rest[i]):
                code_idx = i
                break
        if code_idx == -1 or code_idx + 5 >= len(rest):
            continue

        group_name = rest[code_idx - 1] if code_idx >= 1 else ""
        code = rest[code_idx]
        name = rest[code_idx + 1]
        status_raw = rest[code_idx + 2]
        nature = rest[code_idx + 3]
        attr = rest[code_idx + 4]
        credits = rest[code_idx + 5]
        if not name or name == "课程名称":
            continue

        if current_cat is None:
            current_cat = {"category": nature or "未分类", "requiredCredits": None, "earnedCredits": None, "courses": []}
            categories.append(current_cat)

        course_rec: dict[str, Any] = {
            "code": code,
            "name": name,
            "completed": status_raw.startswith("已修"),
            "status": status_raw or "未修",
            "nature": nature,
            "attr": attr,
            "credits": credits,
        }
        if group_name:
            course_rec["group"] = group_name
        current_cat["courses"].append(course_rec)

    if not categories:
        raise SchemaChangedError("培养方案及完成情况未解析到任何课程体系", system="jwxt")

    total_courses = sum(len(c["courses"]) for c in categories)
    completed_courses = sum(1 for c in categories for item in c["courses"] if item["completed"])
    return {
        "title": plan_title,
        "categoryCount": len(categories),
        "totalCourses": total_courses,
        "completedCourses": completed_courses,
        "categories": categories,
    }


def parse_certificates_html(html_text: str, *, mode: str) -> list[dict[str, str]]:
    """解析可信证明类型列表（mode='types'）或历史生成记录（mode='history'）。"""
    rows: list[dict[str, str]] = []
    if mode == "types":
        for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", html_text, re.S | re.I):
            tds = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
            if len(tds) < 3:
                continue
            seq = clean_cell(tds[0])
            name = clean_cell(tds[1])
            if not seq.isdigit() or not name:
                continue
            m = re.search(r"manageid=([A-Za-z0-9_-]+)", tds[2])
            rows.append({"index": seq, "name": name, "manageId": m.group(1) if m else ""})
        return rows

    # history
    for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", html_text, re.S | re.I):
        tds = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
        if len(tds) < 6:
            continue
        seq = clean_cell(tds[0])
        if not seq.isdigit():
            continue
        view_m = re.search(r"JsMod\(\s*'([^']+)'", tds[5])
        dl_m = re.search(r"operate\(\s*'([^']+)'", tds[5])
        view_path = view_m.group(1) if view_m else ""
        dl_path = dl_m.group(1) if dl_m else ""
        if dl_path and not dl_path.startswith(JWXT_DEFAULT_PREFIX):
            dl_path = JWXT_DEFAULT_PREFIX + dl_path
        rows.append(
            {
                "index": seq,
                "type": clean_cell(tds[1]),
                "appliedAt": clean_cell(tds[2]),
                "email": clean_cell(tds[3]),
                "sendStatus": clean_cell(tds[4]),
                "previewPath": view_path,
                "downloadPath": dl_path,
            }
        )
    return rows


def parse_all_tables(html_text: str) -> list[dict[str, Any]]:
    tables: list[dict[str, Any]] = []
    for m in re.finditer(r"<table([^>]*)>(.*?)</table>", html_text, re.S | re.I):
        attrs, inner = m.group(1), m.group(2)
        tid = re.search(r'id=["\']([^"\']+)["\']', attrs)
        head: list[str] = []
        rows: list[list[str]] = []
        for tr in re.findall(r"<tr[^>]*>(.*?)</tr>", inner, re.S | re.I):
            ths = re.findall(r"<th[^>]*>(.*?)</th>", tr, re.S | re.I)
            if ths:
                head = [clean_cell(x) for x in ths]
                continue
            tds = re.findall(r"<td[^>]*>(.*?)</td>", tr, re.S | re.I)
            cells = [clean_cell(x) for x in tds]
            if cells and any(cells):
                rows.append(cells)
        if rows:
            tables.append({"id": tid.group(1) if tid else "", "columns": head, "rows": rows[:80], "rowCount": len(rows)})
    return tables


def visible_text(html_text: str, limit: int = 3500) -> str:
    t = re.sub(r"(?is)<(script|style|noscript)[^>]*>.*?</\1>", " ", html_text or "")
    t = re.sub(r"<br\s*/?>|</tr>|</p>|</div>", "\n", t, flags=re.I)
    t = htmllib.unescape(re.sub(r"<[^>]+>", " ", t)).replace("\xa0", " ")
    t = re.sub(r"[ \t]+", " ", t)
    lines = [ln.strip() for ln in t.split("\n") if ln.strip() and not ln.strip().startswith("Copyright")]
    t = re.sub(r"\n{3,}", "\n\n", "\n".join(lines))
    return t[:limit] + ("\n…（已截断）" if len(t) > limit else "")


def format_schedule_text(courses: list[dict[str, Any]], weeks: Optional[list[int]] = None) -> str:
    if not courses:
        return "（没有匹配的课程）"
    by_day: dict[int, list[dict[str, Any]]] = defaultdict(list)
    for c in courses:
        by_day[int(c["weekday"])].append(c)
    lines: list[str] = []
    if weeks:
        lines.append(f"（已筛选第 {','.join(str(w) for w in weeks)} 周）")
    for d in sorted(by_day):
        wd = WEEKDAYS[d - 1] if 1 <= d <= 7 else str(d)
        lines.append(f"周{wd}：")
        for c in sorted(by_day[d], key=lambda x: x["classPeriod"]):
            ws = c.get("classWeek") or []
            if len(ws) > 8:
                w_txt = f"{ws[0]}-{ws[-1]}周等{len(ws)}周"
            elif ws:
                w_txt = f"{','.join(str(x) for x in ws)}周"
            else:
                w_txt = c.get("weekRaw") or "未标周次"
            tail = " ".join(x for x in (c.get("teacherName"), c.get("classroom")) if x)
            lines.append(f"  {c['classPeriod']}  {c['courseName']}  [{w_txt}]  {tail}".rstrip())
    return "\n".join(lines)


def validate_safe_jwxt_path(path: str) -> str:
    """严格限制通用只读探测路径：仅允许 /jsxsd/ 站内查询路径，拦截任何写接口与遍历。"""
    p = (path or "").strip()
    if not p.startswith(JWXT_DEFAULT_PREFIX + "/") or p.startswith("//"):
        raise InvalidArgumentError(f"path 必须以 {JWXT_DEFAULT_PREFIX}/ 开头")
    if ".." in p or "\\" in p or re.search(r"[\s\x00-\x1f\x7f]", p) or re.search(r"%2e|%2f|%5c|%00", p, re.I):
        raise InvalidArgumentError("path 含不允许的遍历、空白或转义字符")
    lower = p.lower()
    for bad in FORBIDDEN_PAGE_KEYWORDS:
        if bad in lower:
            raise InvalidArgumentError(f"只读保护：禁止访问含「{bad}」的路径")
    return p


class JwxtAdapter(CampusAdapter):
    """南京林业大学教务系统（jwxt.njfu.edu.cn）只读适配器。"""

    system_id = "jwxt"
    origin = JWXT_ORIGIN
    domain = JWXT_DOMAIN
    service_url = JWXT_SERVICE
    requires_intranet = False

    def __init__(
        self,
        auth: UiaAuthManager,
        *,
        origin: str = JWXT_ORIGIN,
        service_url: str = JWXT_SERVICE,
        opener_factory=None,
    ) -> None:
        super().__init__(auth, origin=origin, service_url=service_url, opener_factory=opener_factory)
        self._prefix: Optional[str] = None
        self._discovered_routes: dict[str, str] = {}

    def authenticated(self, action):
        # The read lanes apply inside the query only, not during CAS/MFA or renewal.
        # All batches/pages and any existing service-session renewal share one budget.
        pacer = jwxt_pacing.PACER
        generation = pacer.begin_read()
        deadline = pacer.clock() + jwxt_pacing.QUERY_BUDGET
        def read(jar):
            with jwxt_pacing.read_scope(deadline,generation):
                return action(jar)
        with jwxt_pacing.query_scope(generation):
            return super().authenticated(read)

    def is_unauthenticated(self, res: HttpResponse) -> bool:
        final = urllib.parse.urlsplit(res.url)
        if res.status == 401 or (final.hostname == "uia.njfu.edu.cn" and
                final.path.partition(";")[0].rstrip("/") == "/authserver/login"):
            return True
        body = jwxt_text(res)
        # Anonymous GETs to both official query forms returned HTTP 200, not 302:
        # a standalone script assigning window.location.href to the school's CAS login.
        # A mere CAS link on a populated page is not evidence of an expired session.
        if re.fullmatch(r"""\s*<script\b[^>]*>\s*(?:window\.|top\.)?location(?:\.href)?\s*=\s*(["'])https://uia\.njfu\.edu\.cn/authserver/login\?[^'"<>\s]+\1\s*;?\s*</script>\s*""",
                        body, re.I):
            return True
        # The authenticated portal includes a logout/menu link. Its existence is not a login page.
        hint = re.search(r'''<input\b[^>]*type\s*=\s*["']?password\b|用户没有登录|请先登录系统|请重新登录''', body, re.I)
        if hint and final.path.rsplit("/",1)[-1] in ("xsksap_ksmc","xsksap_list","loadXsxkjgList") and body.lstrip("\ufeff \t\r\n").startswith("{"):
            # A JSON field/advisory is not the HTML login page. Follow explicit structured
            # gateway status for these read endpoints; a refusal/rate limit must not renew CAS.
            try:
                obj=json.loads(body.lstrip("\ufeff"))
            except ValueError:
                obj=None
            if isinstance(obj,dict):
                try:
                    check_result_status(obj,"academic_result")
                except AuthExpiredError:
                    return True
                except NjfuError:
                    return False
                if str(obj.get("code")) in ("0","200") and any(isinstance(obj.get(k),list) for k in ("data","rows","items")):
                    return False
        if not hint:
            return False
        # Do not mistake a dormant timeout handler or help text on an authenticated
        # form for an actual login challenge. Standalone JS alerts still count.
        page = re.sub(r"(?is)<!--.*?-->|<(script|style|noscript)\b[^>]*>.*?</\1>", "", body)
        if re.search(r'''<input\b[^>]*type\s*=\s*["']?password\b''', page, re.I):
            return True
        if re.search(r'''<(?:select|table)\b''',page,re.I) and not re.search(
                r"(?:^|>)\s*(?:用户没有登录|请先登录系统|请重新登录)[。！! ]*(?:<|$)",page):
            return False
        return bool(re.search(r"用户没有登录|请先登录系统|请重新登录",visible_text(page)) or
                    re.search(r'''<script\b[^>]*>\s*(?:window\.)?alert\s*\([^)]*(?:用户没有登录|请先登录系统|请重新登录)''',body,re.I))

    def _route(self, key: str) -> str:
        if key in self._discovered_routes:
            return self._discovered_routes[key]
        prefix = self._prefix if self._prefix is not None else JWXT_DEFAULT_PREFIX
        return prefix + DEFAULT_REL_ROUTES[key]

    def _raw_request(
        self,
        jar: http.cookiejar.CookieJar,
        path: str,
        *,
        method: str = "GET",
        form_data: Optional[dict[str, str]] = None,
        referer: Optional[str] = None,
    ) -> str:
        try:
            res = self.request_raw(jar, path, method=method, form_data=form_data,
                                   referer=referer or self._route("main"))
        except NjfuError as exc:
            # School error pages can include personal records. Preserve the error class,
            # status and retry guidance but never return the transport's page excerpt via RPC.
            exc.detail = None
            raise
        text = jwxt_text(res)
        if urllib.parse.urlsplit(res.url).path.endswith("/xsrkxz.htmlx"):
            raise SchemaChangedError("教务返回入口选择而非查询结果", kind="academic_entry", system="jwxt")
        return text

    def _detect_and_load_main(self, jar: http.cookiejar.CookieJar) -> tuple[str, list[dict[str, str]]]:
        candidates = (
            ("/jsxsd", "/jsxsd/framework/xsMainV.jsp"),
            ("/jsxsd", "/jsxsd/framework/xsMain.jsp"),
            ("", "/framework/main.jsp"),
        )
        last_err: Optional[Exception] = None
        for prefix, path in candidates:
            try:
                html_text = self._raw_request(jar, path, method="GET", referer=path)
                mods = parse_modules_html(html_text, prefix=prefix)
                if mods:
                    self._prefix = prefix
                    self._discovered_routes["main"] = path
                    return path, mods
            except Exception as e:
                last_err = e
                if isinstance(e, SchemaChangedError):
                    continue
                raise
        if last_err is not None:
            raise last_err
        raise SchemaChangedError("未能从教务主菜单提取到功能链接", system="jwxt")

    def _ensure_prefix(self) -> None:
        if self._prefix is None:
            self._prefix = JWXT_DEFAULT_PREFIX

    @staticmethod
    def _infer_current_semester(today: Optional[datetime.date] = None) -> str:
        d = today or datetime.date.today()
        if d.month >= 8:
            return f"{d.year}-{d.year + 1}-1"
        if d.month <= 1:
            return f"{d.year - 1}-{d.year}-1"
        return f"{d.year - 1}-{d.year}-2"

    def get_calendar(self, *, semester: Optional[str] = None) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            path = self._route("calendar")
            if semester:
                html_text = self._raw_request(jar, path, method="POST", form_data={"xnxq01id": semester}, referer=path)
            else:
                html_text = self._raw_request(jar, path, method="GET")
            data = parse_calendar_html(html_text)
            return self.envelope(**data)

        return self.authenticated(action)

    def get_modules(self) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            main_path, mods = self._detect_and_load_main(jar)
            return self.envelope(mainPath=main_path, detectedPrefix=self._prefix or "/", count=len(mods), modules=mods)

        return self.authenticated(action)

    def get_profile(self) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            html_text = self._raw_request(jar, self._route("profile"), method="GET")
            prof = parse_profile_html(html_text)
            return self.envelope(count=len(prof), profile=prof)

        return self.authenticated(action)

    def get_schedule(
        self,
        *,
        weeks: Optional[list[int]] = None,
        semester: Optional[str] = None,
        fmt: str = "text",
    ) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            path = self._route("schedule")
            if semester:
                html_text = self._raw_request(jar, path, method="POST", form_data={"xnxq01id": semester})
            else:
                html_text = self._raw_request(jar, path, method="GET")
            courses = parse_schedule_html(html_text)
            total = len(courses)
            if weeks:
                want = set(weeks)
                courses = [c for c in courses if any(w in want for w in c.get("classWeek") or [])]
            extra = {"courses": courses} if fmt == "json" else {"text": format_schedule_text(courses, weeks)}
            return self.envelope(semester=semester or "current", count=len(courses), total=total, **extra)

        return self.authenticated(action)

    def lookup_schedule(
        self,
        *,
        kind: str,
        query: str,
        semester: Optional[str] = None,
        week: Optional[int] = None,
    ) -> dict[str, Any]:
        """统一查询全校班级课表 / 教师课表 / 课程课表。"""
        mapping = {
            "class": ("class_schedule", "class_schedule_query", "skbj", "班级"),
            "teacher": ("teacher_schedule", "teacher_schedule_query", "skjs", "教师"),
            "course": ("course_schedule", "course_schedule_query", "kcmc", "课程"),
        }
        if kind not in mapping:
            raise InvalidArgumentError("kind 仅支持 class / teacher / course")
        ep_key, ref_key, field_name, label = mapping[kind]

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            sem = semester or self._infer_current_semester()
            form = {
                "xnxqh": sem,
                "kbjcmsid": DEFAULT_KBJCMSID,
                "skyx": "",
                "zc1": str(week) if week else "",
                "zc2": str(week) if week else "",
                "skxq1": "",
                "skxq2": "",
                "jc1": "",
                "jc2": "",
                field_name: query.strip(),
            }
            html_text = self._raw_request(jar, self._route(ep_key), method="POST", form_data=form, referer=self._route(ref_key))
            items = parse_timetable_grid(html_text, entity_label=label)
            return self.envelope(kind=kind, query=query.strip(), semester=sem, week=week, count=len(items), items=items[:30])

        return self.authenticated(action)

    def get_classrooms(
        self,
        *,
        week: int,
        semester: Optional[str] = None,
        campus: str = "",
        match: str = "",
        weekday: Optional[int] = None,
        slot: Optional[str] = None,
    ) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            sem = semester or self._infer_current_semester()
            xqid, campus_name = CAMPUS_MAP.get(campus.strip(), (campus.strip() or "1", campus.strip() or "本部"))
            html_text = self._raw_request(
                jar,
                self._route("classrooms"),
                method="POST",
                form_data={
                    "xnxqh": sem,
                    "kbjcmsid": DEFAULT_KBJCMSID,
                    "skyx": "",
                    "xqid": xqid,
                    "jzwid": "",
                    "zc1": str(week),
                    "zc2": str(week),
                    "xq": "1",
                    "xq2": "7",
                    "jc1": "1",
                    "jc2": "12",
                },
                referer=self._route("classrooms_query"),
            )
            rooms = parse_classroom_grid(html_text)
            if slot and any(r["slotsPerDay"] != len(CLASSROOM_SLOTS) for r in rooms):
                raise SchemaChangedError("教室课表节次与可选时段不一致", system="jwxt")
            if match:
                rooms = [r for r in rooms if match in r["classroom"]]
            payload = self.envelope(
                semester=sem,
                week=week,
                campus=campus_name,
                campusId=xqid,
                count=len(rooms),
                items=[
                    {
                        "classroom": r["classroom"],
                        "freeSlots": r["freeSlots"],
                        "busy": [f"周{WEEKDAYS[b['day'] - 1]}/{b['slot']}" for b in r["busy"]],
                    }
                    for r in rooms
                ],
            )
            if weekday and slot:
                free = [
                    r["classroom"]
                    for r in rooms
                    if not any(b["day"] == weekday and b["slot"] == slot for b in r["busy"])
                ]
                payload["query"] = f"第{week}周 周{WEEKDAYS[weekday - 1]} {slot}"
                payload["freeRooms"] = free
                payload["freeCount"] = len(free)
            return payload

        return self.authenticated(action)

    def get_grades(
        self,
        *,
        kind: str = "course",
        semester: str = "",
        course: str = "",
        display_mode: str = "all",
        only_failed: bool = False,
        include_makeup: bool = False,
    ) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            if kind == "course":
                form = {
                    "kksj": semester,
                    "kcxz": "",
                    "kcsx": "",
                    "kcmc": course,
                    "xsfs": display_mode or "all",
                }
                if only_failed:
                    form["zxsbjg"] = "1"
                if include_makeup:
                    form["sfxsbcxq"] = "1"
                html_text = self._raw_request(
                    jar, self._route("grades_list"), method="POST", form_data=form, referer=self._route("grades_query")
                )
                cols, items = parse_datalist_table(html_text, table_id="dataList")
                semesters = sorted({it.get("开课学期", "") for it in items if it.get("开课学期")})
                return self.envelope(kind=kind, count=len(items), columns=cols, semesters=semesters, items=items)

            if kind == "level":
                html_text = self._raw_request(jar, self._route("level_exams"), method="GET")
                cols, items = parse_datalist_table(html_text, table_id="dataList")
                return self.envelope(kind=kind, count=len(items), columns=cols, items=items)

            if kind == "recognition":
                html_text = self._raw_request(jar, self._route("grade_recognition"), method="GET")
                cols, items = parse_datalist_table(html_text, table_id=None)
                return self.envelope(kind=kind, count=len(items), columns=cols, items=items)

            if kind == "policy":
                html_text = self._raw_request(
                    jar,
                    self._route("policy_grades_list"),
                    method="POST",
                    form_data={"xnxqid": semester, "kcxx": course},
                    referer=self._route("policy_grades_query"),
                )
                cols, items = parse_datalist_table(html_text, table_id=None)
                return self.envelope(kind=kind, count=len(items), columns=cols, items=items)

            if kind == "bonus":
                html_text = self._raw_request(jar, self._route("bonus_points"), method="GET")
                if _FEATURE_CLOSED_PAT.search(html_text):
                    return self.envelope(
                        kind=kind,
                        available=False,
                        notice=visible_text(html_text, limit=200),
                        count=0,
                        items=[],
                    )
                cols, items = parse_datalist_table(html_text, table_id=None)
                return self.envelope(kind=kind, available=True, count=len(items), columns=cols, items=items)

            raise InvalidArgumentError("kind 仅支持 course / level / recognition / policy / bonus")

        return self.authenticated(action)

    def _academic_result(self, jar, kind, form, fields, *, term_fixed=True):
        """Read only a code-owned result endpoint. A page can select a supported
        template, not a host, arbitrary route, filter, or an action to execute."""
        exam = kind == "exams"
        ref = self._route("exams_query" if exam else "selected_query")
        ep = self._route("exams_list" if exam else "selected_list")
        form_marker, use_get = declared_request(form, self.origin + ref, kind)
        result_marker = form_marker
        def request(page, marker, use_get):
            args = {**(marker or {}), **fields, "pageNum": str(page), "pageSize": "100"}
            if use_get:
                return self._raw_request(jar, ep + "?" + urllib.parse.urlencode(args),
                                         referer=ref if form_marker is not None else ep)
            return self._raw_request(jar, ep, method="POST", form_data=args, referer=ref)
        if form_marker is not None:
            items = paginated(lambda page: request(page, form_marker, use_get), kind)
        else:
            # The selection page may load the same read endpoint in a frame or
            # a GET form. Honour the method, never the page's arbitrary URL or IDs.
            extra, form_get = (None, False) if exam else declared_request(
                form, self.origin + ref, kind, html_form=True)
            fields = {**(extra or {}), **fields}
            if form_get:
                raw = self._raw_request(jar, ep + "?" + urllib.parse.urlencode(fields), referer=ref)
            else:
                raw = self._raw_request(jar, ep, method="POST", form_data=fields, referer=ref)
            is_json = raw.lstrip("\ufeff \t\r\n").startswith(("{","["))
            if not is_json and _FEATURE_CLOSED_PAT.search(visible_text(raw)):
                raise SchemaChangedError("查询暂未开放", kind="exam_closed" if exam else "selection_closed", system="jwxt")
            if not is_json:
                result_marker = declared_params(raw, self.origin + ep, kind)
                frame = not exam and not form and not result_marker and declared_request(
                    raw,self.origin+ep,kind,html_form=True)[0] is not None and not re.search(r"<table\b",raw,re.I)
                if (frame or result_marker is not None) and not term_fixed:
                    # Some deployments put the academic-term selector on the result shell,
                    # not the initial form. A real school default beats calendar inference.
                    selector = _ExamSelects()
                    selector.feed(raw)
                    options = selector.fields.get("xnxqid") or selector.fields.get("hidden_term", [])
                    selected = next((v for v, _, sel in options if sel), options[0][0] if options else "")
                    if re.fullmatch(r"\d{4}-\d{4}-[123]", selected):
                        fields = {**fields, "xnxqid": selected}
                if frame:
                    return self._academic_result(jar,kind,raw,fields,term_fixed=True)
                if not exam and not form and re.match(r"(?is)\s*<(?:tr|tbody)\b",raw):
                    # Only a rows-only response needs a parent header for column alignment.
                    form = self._raw_request(jar,ref)
            # An HTML GET may itself return a paginated list.
            items = serve_table(raw, form_page="", base_url=self.origin + ep, kind=kind,
                request=lambda page, marker, get: request(page, marker, get or (is_json and form_get)))
            if items is None:
                cols, items = parse_academic_table(raw, exams=exam, form=form)
                is_log = fields.get("lx") == "xkrz" or (not exam and bool(re.search(
                    r"(?i)<(?:title|h[1-4]|caption)\b[^>]*>\s*(?:学生)?选课(?:日志|操作记录)",raw)))
                return cols, items, is_log, fields["xnxqid"]
        return (list(dict.fromkeys(k for row in items for k in row)), items,
                (result_marker or {}).get("lx") == "xkrz" or fields.get("lx") == "xkrz", fields["xnxqid"])

    def get_exams(
        self,
        *,
        semester: Optional[str] = None,
        exam_name: str = "",
        term_type: str = "",
    ) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            # Same initial request and CAS service as upstream njfu_jw_exams.
            # xsksap_query is a Referer, not a mandatory page to fetch.
            sem = semester or self._infer_current_semester()
            xqlb = TERM_TYPE_MAP.get(term_type.strip(), "")
            raw = self._raw_request(jar,
                f"{self._route('exams_sessions')}?xnxqid={urllib.parse.quote(sem, safe='')}",
                method="POST", form_data={}, referer=self._route("exams_query"))
            form_page = ""
            if raw.lstrip("\ufeff \r\n\t").startswith("<"):
                # Some variants return a populated selector or a table instead of JSON.
                if _FEATURE_CLOSED_PAT.search(visible_text(raw)):
                    raise SchemaChangedError("考试查询暂未开放", kind="exam_closed", system="jwxt")
                form_page = raw
                selects = _ExamSelects()
                selects.feed(raw)
                options = selects.fields.get("xnxqid", [])
                selected = next((v for v, _, sel in options if sel), options[0][0] if options else "")
                if re.fullmatch(r"\d{4}-\d{4}-[123]",selected):
                    if semester and semester != selected:
                        raise SchemaChangedError("考试批次学期不符",kind="exam_schema",system="jwxt")
                    sem = selected
                if "kw0401id" not in selects.fields and declared_params(
                        raw,self.origin+self._route("exams_sessions"),"exams") is not None:
                    c,items,_,_ = self._academic_result(jar,"exams",raw,{"xnxqid":sem,"xqlb":xqlb})
                    if exam_name.strip():
                        items = [r for r in items if exam_name.strip().casefold() in r.get("考试场次","").casefold()]
                    return self.envelope(semester=sem, sessionCount=None, sessions=[], scope="semester",
                                         count=len(items), columns=c, items=items)
                sessions = [{"id":v, "name":label.strip()} for v,label,_ in selects.fields.get("kw0401id",[]) if v.strip()]
                if not sessions:
                    raise SchemaChangedError("批次页没有可核实的列表",kind="exam_schema",system="jwxt")
            else:
                sessions = parse_exam_sessions(raw)

            targets = sessions
            if exam_name.strip():
                kw = exam_name.strip().lower()
                targets = [s for s in sessions if kw in s["name"].lower()]

            all_items: list[dict[str, str]] = []
            cols: list[str] = []
            missing = 0
            first_failure = None
            # Ten seconds between physical requests. Limit the work to the existing
            # 60-batch ceiling and return only explicitly labeled verified partials.
            budget_targets = targets[:60]
            if len(targets) > len(budget_targets):
                missing = len(targets) - len(budget_targets)
                first_failure = "academic_busy"
            for index, sess in enumerate(budget_targets):
                try:
                    c, items, _, _ = self._academic_result(jar, "exams", form_page,
                        {"xnxqid": sem, "kw0401id": sess["id"], "xqlb": xqlb})
                except SchemaChangedError as exc:
                    # An unreadable batch must not hide confirmed appointments in other batches.
                    # Stop on authentication, gateway, pagination or access failures.
                    if exc.kind not in ("exam_table", "exam_header"):
                        raise
                    first_failure = first_failure or exc.kind
                    missing += 1
                    continue
                except NjfuError as exc:
                    if exc.kind != "academic_busy":
                        raise
                    # Never count incomplete/empty as a full report. The caller
                    # already guards saved data and exam counts via missingBatches.
                    if not all_items:
                        raise
                    missing += len(budget_targets) - index
                    break
                if c and not cols:
                    cols = c
                for it in items:
                    it["考试批次"] = sess["name"]
                    all_items.append(it)

            if missing and not all_items:
                if first_failure == "academic_busy":
                    raise NjfuError("教务批次过多，本次只查到部分空记录",kind=first_failure,system="jwxt")
                raise SchemaChangedError("没有可核实的考试明细",kind=first_failure,system="jwxt")
            return self.envelope(
                semester=sem,
                sessionCount=len(sessions),
                missingBatches=missing,
                sessions=[s["name"] for s in sessions],
                count=len(all_items),
                columns=cols,
                items=all_items,
            )

        return self.authenticated(action)

    def get_plan(
        self,
        *,
        kind: str = "execution",
        semester: Optional[str] = None,
        years: int = 4,
        start_year: Optional[int] = None,
        detail: bool = False,
    ) -> dict[str, Any]:
        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            if kind == "completion":
                html_text = self._raw_request(jar, self._route("plan_completion"), method="GET")
                parsed = parse_plan_completion_html(html_text)
                return self.envelope(kind=kind, **parsed)

            if kind == "progress":
                html_text = self._raw_request(jar, self._route("plan_progress"), method="GET")
                cols, items = parse_datalist_table(html_text, table_id="dataList")
                return self.envelope(kind=kind, count=len(items), columns=cols, items=items)

            if kind != "execution":
                raise InvalidArgumentError("kind 仅支持 execution / completion / progress")

            html_text = self._raw_request(
                jar,
                self._route("plan_list"),
                method="POST",
                form_data={"xnxq": semester or "", "kctxs": "", "kcsx": "", "kctx": ""},
                referer=self._route("plan_query"),
            )
            _, items = parse_datalist_table(html_text, table_id="dataList")

            by_sem: dict[str, list[dict[str, str]]] = defaultdict(list)
            for it in items:
                sem_val = (it.get("开课学期") or "").strip() or "未标注学期"
                if semester and sem_val != semester:
                    continue
                if start_year and sem_val[:4].isdigit():
                    y = int(sem_val[:4])
                    if y < start_year or y >= start_year + years:
                        continue
                by_sem[sem_val].append(it)

            terms: list[dict[str, Any]] = []
            total_courses = 0
            total_credits = 0.0
            for sem_key in sorted(by_sem):
                sem_items = by_sem[sem_key]
                credits = 0.0
                for it in sem_items:
                    try:
                        credits += float(it.get("学分") or 0)
                    except ValueError:
                        pass
                courses = [
                    {
                        "code": it.get("课程编号", ""),
                        "name": it.get("课程名称", ""),
                        "credits": it.get("学分", ""),
                        "hours": it.get("总学时", ""),
                        "exam": it.get("考核方式", ""),
                        "dept": it.get("开课单位", ""),
                        "attr": it.get("课程属性", ""),
                        "nature": it.get("课程性质", ""),
                    }
                    if detail
                    else {"name": it.get("课程名称", ""), "credits": it.get("学分", "")}
                    for it in sem_items
                ]
                total_courses += len(sem_items)
                total_credits += credits
                terms.append({"semester": sem_key, "count": len(sem_items), "credits": round(credits, 1), "courses": courses})

            return self.envelope(kind=kind, totalCourses=total_courses, totalCredits=round(total_credits, 1), terms=terms)

        return self.authenticated(action)

    def get_selection(self, *, kind: str = "result", semester: Optional[str] = None) -> dict[str, Any]:
        if kind not in ("result", "preselect"):
            raise InvalidArgumentError("kind 仅支持 result / preselect")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            ep = self._route("selected_list" if kind == "result" else "preselect_list")
            ref = self._route("selected_query" if kind == "result" else "preselect_query")
            # Upstream njfu_jw_selection posts the term directly to the list endpoint.
            sem = semester or self._infer_current_semester()
            if kind == "result":
                cols, items, is_log, sem = self._academic_result(jar, "selection", "", {"xnxqid":sem},
                                                                term_fixed=bool(semester))
            else:
                html_text = self._raw_request(jar, ep, method="POST", form_data={"xnxqid": sem}, referer=ref)
                cols, items = parse_academic_table(html_text, exams=False)
                is_log = False
            return self.envelope(kind=kind, semester=sem, selectionLog=is_log, count=len(items), columns=cols, items=items)

        return self.authenticated(action)

    def get_certificates(self, *, mode: str = "history") -> dict[str, Any]:
        if mode not in ("types", "history"):
            raise InvalidArgumentError("mode 仅支持 types / history")

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            self._ensure_prefix()
            ep = self._route("cert_types" if mode == "types" else "cert_history")
            html_text = self._raw_request(jar, ep, method="GET")
            items = parse_certificates_html(html_text, mode=mode)
            return self.envelope(mode=mode, count=len(items), items=items)

        return self.authenticated(action)

    def fetch_readonly_page(self, *, path: str) -> dict[str, Any]:
        safe_path = validate_safe_jwxt_path(path)

        def action(jar: http.cookiejar.CookieJar) -> dict[str, Any]:
            html_text = self._raw_request(jar, safe_path, method="GET")
            title_m = re.search(r"<title[^>]*>(.*?)</title>", html_text, re.S | re.I)
            return self.envelope(
                path=safe_path,
                title=clean_cell(title_m.group(1)) if title_m else "",
                tables=parse_all_tables(html_text),
                links=parse_modules_html(html_text)[:80],
                text=visible_text(html_text),
            )

        return self.authenticated(action)
