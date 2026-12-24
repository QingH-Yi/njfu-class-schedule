"""统一业务门面（CampusService）：集中管理工具元数据、入参校验与子系统分发。"""

from __future__ import annotations

import platform
import re
from typing import Any, Callable, Optional

from . import SERVER_NAME, __version__
from .adapters.badminton import BadmintonAdapter
from .adapters.base import utc_local_now_iso
from .adapters.bus import BusAdapter, DIRECTIONS as BUS_DIRECTIONS
from .adapters.ehall import EhallAdapter
from .adapters.icard import IcardAdapter
from .adapters.jwxt import CLASSROOM_SLOTS, JwxtAdapter, validate_safe_jwxt_path
from .adapters.library import LibraryAdapter
from .adapters.zhxg import ZhxgAdapter
from .auth import EHALL_SERVICE, JWXT_SERVICE, UiaAuthManager, ZHXG_SERVICE
from .config import ConfigPaths, get_paths, inspect_local_status
from .errors import InvalidArgumentError

SEMESTER_RE = r"^\d{4}-\d{4}-[123]$"
DATE_RE = r"^\d{4}-\d{2}-\d{2}$"
DATETIME_RE = r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$"
CONTROL_RE = re.compile(r"[\x00-\x1f\x7f]")

READ_ONLY_ANNOTATIONS = {
    "readOnlyHint": True,
    "destructiveHint": False,
    "idempotentHint": True,
    "openWorldHint": True,
}
AUTH_ACT_ANNOTATIONS = {
    "readOnlyHint": False,
    "destructiveHint": False,
    "idempotentHint": True,
    "openWorldHint": True,
}
WRITE_ACT_ANNOTATIONS = {
    "readOnlyHint": False,
    "destructiveHint": False,
    "idempotentHint": False,
    "openWorldHint": True,
}

TOOLS: list[dict[str, Any]] = [
    {
        "name": "njfu_status",
        "title": "环境与会话自检",
        "description": "离线检查本机凭据/会话权限与熔断状态（不读密码或 Cookie）；probe=true 时测公网入口连通性。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "probe": {"type": "boolean", "description": "是否探测公开入口连通性，默认 false。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "环境与会话自检", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_login_begin",
        "title": "登录 / 触发双因子短信",
        "description": "登录统一身份认证（可选传 studentNo+password 存本机 0600）。新设备触发双因子时自动发短信并返回 status=sms_sent。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "studentNo": {"type": "string", "maxLength": 40, "description": "可选：学号/工号（须与 password 同传）。"},
                "password": {"type": "string", "maxLength": 128, "description": "可选：密码（仅存本机 0600，不回显）。"},
                "service": {"type": "string", "enum": ["jwxt", "ehall", "zhxg"], "description": "目标子系统，默认 jwxt。"},
                "sendSms": {"type": "boolean", "description": "触发双因子时是否立即发短信，默认 true。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "登录 / 触发双因子短信", **AUTH_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_login_verify",
        "title": "提交双因子验证码",
        "description": "提交短信验证码完成登录，默认自动设为可信设备并持久保存会话。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "code": {"type": "string", "maxLength": 16, "description": "收到的短信验证码。"},
                "trustDevice": {"type": "boolean", "description": "是否设为可信设备，默认 true。"},
            },
            "required": ["code"],
            "additionalProperties": False,
        },
        "annotations": {"title": "提交双因子验证码", **AUTH_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_refresh_login",
        "title": "续期统一认证会话",
        "description": "复用现有 TGC 换票续期；force=true 时强制重登并尝试解除熔断。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "force": {"type": "boolean", "description": "是否强制重登，默认 false。"},
                "service": {"type": "string", "enum": ["jwxt", "ehall", "zhxg"], "description": "目标子系统，默认 jwxt。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "续期统一认证会话", **AUTH_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_calendar",
        "title": "教学周历查看",
        "description": "只读查询教学周历：返回开学日期、全部教学周起止日期及今天对应的教学周次。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，省略查当前学期。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "教学周历查看", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_schedule",
        "title": "个人学期课表",
        "description": "只读查询个人学期理论课表（含精确节次与单双周）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "weeks": {
                    "type": "array",
                    "items": {"type": "integer", "minimum": 1, "maximum": 30},
                    "maxItems": 30,
                    "description": "按周次筛选（1-30），省略返回全学期。",
                },
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，如 2026-2027-1。"},
                "format": {"type": "string", "enum": ["text", "json"], "description": "返回格式，默认 text。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "个人学期课表", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_lookup_schedule",
        "title": "班级 / 教师 / 课程课表查询",
        "description": "只读查询全校班级课表、教师课表或课程课表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {"type": "string", "enum": ["class", "teacher", "course"], "description": "class=班级 / teacher=教师 / course=课程。"},
                "query": {"type": "string", "maxLength": 60, "description": "班级号、教师姓名或课程名称关键词。"},
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，省略按当前学期。"},
                "week": {"type": "integer", "minimum": 1, "maximum": 30, "description": "可选：按单周筛选（1-30）。"},
            },
            "required": ["kind", "query"],
            "additionalProperties": False,
        },
        "annotations": {"title": "班级 / 教师 / 课程课表查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_classrooms",
        "title": "教室课表 / 空闲教室",
        "description": "只读查询教室占用；同时传 weekday 和 slot 时额外返回空闲教室列表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "week": {"type": "integer", "minimum": 1, "maximum": 30, "description": "周次（1-30），必填。"},
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，省略按当前学期。"},
                "campus": {"type": "string", "maxLength": 40, "description": "校区：本部(默认)/汤山/淮安/白马。"},
                "match": {"type": "string", "maxLength": 50, "description": "教室名关键词（如 502、9A）。"},
                "weekday": {"type": "integer", "minimum": 1, "maximum": 7, "description": "星期（1-7），须与 slot 同传。"},
                "slot": {"type": "string", "enum": CLASSROOM_SLOTS, "description": "大节：0102/0304/0506/0708/091011，须与 weekday 同传。"},
            },
            "required": ["week"],
            "additionalProperties": False,
        },
        "annotations": {"title": "教室课表 / 空闲教室", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_grades",
        "title": "成绩与加分查询",
        "description": "只读查询成绩：course=课程成绩(默认) / level=等级考试(CET等) / recognition=成绩认定 / policy=形势与政策 / bonus=发展因素加分。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {
                    "type": "string",
                    "enum": ["course", "level", "recognition", "policy", "bonus"],
                    "description": "查询类别，默认 course。",
                },
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "开课学期，省略查全部。"},
                "course": {"type": "string", "maxLength": 100, "description": "课程名关键词。"},
                "displayMode": {
                    "type": "string",
                    "enum": ["all", "max"],
                    "description": "all=全部/原始成绩(默认)，max=最好成绩（仅 course）。",
                },
                "onlyFailed": {"type": "boolean", "description": "只看未及格课程，默认 false（仅 course）。"},
                "includeMakeup": {"type": "boolean", "description": "是否包含补重成绩，默认 false（仅 course）。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "成绩与加分查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_exams",
        "title": "考试安排查询",
        "description": "只读查询考试安排：自动拉取该学期全部考试批次并返回考试时间、考场与座位号。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，省略按当前学期。"},
                "examName": {"type": "string", "maxLength": 80, "description": "可选：考试批次关键词（如 期末、新庄、补考）。"},
                "termType": {"type": "string", "enum": ["期初", "期中", "期末", "1", "2", "3"], "description": "可选：学期类别。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "考试安排查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_profile",
        "title": "学籍卡片",
        "description": "只读查询学籍卡片信息（身份证、手机号、邮箱、住址等自动脱敏）。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        "annotations": {"title": "学籍卡片", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_plan",
        "title": "培养方案 / 执行计划 / 教学进程",
        "description": "只读查询培养管理数据：execution=执行计划(默认) / completion=培养方案及完成情况(应修与已修学分) / progress=教学进程。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {
                    "type": "string",
                    "enum": ["execution", "completion", "progress"],
                    "description": "查询类别，默认 execution。",
                },
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "单学期过滤（仅 execution）。"},
                "years": {"type": "integer", "minimum": 1, "maximum": 8, "description": "学年数，默认 4（仅 execution）。"},
                "startYear": {"type": "integer", "minimum": 2000, "maximum": 2100, "description": "起始学年（仅 execution）。"},
                "detail": {"type": "boolean", "description": "是否返回学时/考核方式/开课单位（仅 execution）。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "培养方案 / 执行计划 / 教学进程", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_selection",
        "title": "预选与选课结果查询",
        "description": "严格只读查询选课管理数据：result=选课结果查询(默认) / preselect=学生预选查询。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {"type": "string", "enum": ["result", "preselect"], "description": "result=选课结果 / preselect=预选查询。"},
                "semester": {"type": "string", "pattern": SEMESTER_RE, "description": "学年学期，省略按当前学期。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "预选与选课结果查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_certificates",
        "title": "可信证明查询",
        "description": "严格只读查询可信证明：history=历史生成记录与预览/下载路径(默认) / types=支持生成的可信证明类型列表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "mode": {"type": "string", "enum": ["history", "types"], "description": "history=历史记录 / types=可生成类型。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "可信证明查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_modules",
        "title": "教务功能菜单",
        "description": "只读列出教务系统当前账号可用的全部功能菜单及路径。",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
        "annotations": {"title": "教务功能菜单", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_jw_page",
        "title": "教务只读页面探测",
        "description": "受限只读 GET 抓取教务 /jsxsd/ 站内查询页，自动拒绝写路径与外站链接。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "path": {"type": "string", "maxLength": 500, "description": "以 /jsxsd/ 开头的站内只读路径。"},
            },
            "required": ["path"],
            "additionalProperties": False,
        },
        "annotations": {"title": "教务只读页面探测", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_ehall_card",
        "title": "一卡通余额查询",
        "description": "只读查询校园一卡通当前余额（元）；includeSummary=true 时顺带返回图书已借册数与当前教学周。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "includeSummary": {"type": "boolean", "description": "是否附带图书借阅册数与当前周次，默认 false。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "一卡通余额查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_ehall_notices",
        "title": "融合门户通知公告",
        "description": "只读查询通知公告与校园资讯：dept=本人所属学院通知公告(默认) / school=南林要闻 / columns=列出全校可查站点栏目；也支持按 site/column 指定任意单位。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "scope": {"type": "string", "enum": ["dept", "school", "columns"], "description": "查询范围，默认 dept。"},
                "site": {"type": "string", "maxLength": 60, "description": "可选：单位或站点关键词（如 学生工作部、教务处）。"},
                "column": {"type": "string", "maxLength": 60, "description": "可选：栏目关键词（如 通知公告、校园快讯、学术交流）。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "返回条数，默认 10。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "融合门户通知公告", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_zhxg_leave_list",
        "title": "请假与销假记录查询",
        "description": "只读查询智慧学工「我的请假」与关联销假记录（脱敏手机号），默认附带未读数及近期流程通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "status": {
                    "type": "string",
                    "enum": ["all", "pending", "approved", "rejected", "draft", "unreported"],
                    "description": "状态过滤：all(默认)/pending(审核中)/approved(已通过)/rejected(退回)/draft(草稿)/unreported(待销假)。",
                },
                "page": {"type": "integer", "minimum": 1, "maximum": 100, "description": "页码，默认 1。"},
                "pageSize": {"type": "integer", "minimum": 1, "maximum": 100, "description": "每页条数，默认 20。"},
                "includeNotifications": {"type": "boolean", "description": "是否附带请假流程通知，默认 true。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "请假与销假记录查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_zhxg_leave_detail",
        "title": "请假详情与审批流程",
        "description": "只读查询单条请假完整详情、服务端审批节点日志（提交/辅导员审核/意见）、关联销假状态及对应全流程通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "leaveId": {"type": "string", "maxLength": 64, "description": "请假单 ID（来自 njfu_zhxg_leave_list）。"},
                "includeReportBack": {"type": "boolean", "description": "是否附带关联销假单详情，默认 true。"},
                "includeNotifications": {"type": "boolean", "description": "是否附带匹配该请假单的全部流程通知，默认 true。"},
            },
            "required": ["leaveId"],
            "additionalProperties": False,
        },
        "annotations": {"title": "请假详情与审批流程", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_zhxg_leave_notifications",
        "title": "请假全流程通知查询",
        "description": "只读查询请假/销假各环节系统通知（提交、审批通过/退回、销假提醒、销假通过）与未读数；传 notificationId 可读原文。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "description": "返回条数，默认 20。"},
                "onlyUnread": {"type": "boolean", "description": "是否只看未读通知，默认 false。"},
                "leaveId": {"type": "string", "maxLength": 64, "description": "可选：只看与指定请假单关联的流程通知。"},
                "notificationId": {"type": "string", "maxLength": 64, "description": "可选：查看单条通知详情原文。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "请假全流程通知查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_zhxg_leave_apply",
        "title": "发起请假 / 续假申请",
        "description": "发起智慧学工请假或续假（自动匹配请假类型并检查天数与未销假状态）。默认 dryRun=true 仅核对不提交；用户确认后传 dryRun=false 提交并返回最新状态与流程通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "startTime": {"type": "string", "pattern": DATETIME_RE, "description": "申请出校时间，格式 YYYY-MM-DD HH:MM。"},
                "endTime": {"type": "string", "pattern": DATETIME_RE, "description": "预计返校时间，格式 YYYY-MM-DD HH:MM。"},
                "reason": {"type": "string", "maxLength": 300, "description": "外出事由。"},
                "destination": {"type": "string", "maxLength": 200, "description": "外出地点。"},
                "category": {
                    "type": "string",
                    "enum": ["事假", "病假", "因公", "其他", "1", "2", "3", "4"],
                    "description": "请假类别，默认 事假。",
                },
                "phone": {"type": "string", "maxLength": 24, "description": "可选：联系电话，省略自动读取学工档案手机号。"},
                "parentNotified": {"type": "boolean", "description": "本人承诺家长已知悉并负责安全，须为 true（默认 true）。"},
                "leaveTypeCode": {"type": "string", "maxLength": 32, "description": "可选：时长匹配多个请假类型时指定类型代码。"},
                "extendLeaveId": {"type": "string", "maxLength": 64, "description": "可选：续假时传原请假单 leaveId。"},
                "saveDraft": {"type": "boolean", "description": "是否仅存草稿不提交审批，默认 false。"},
                "dryRun": {"type": "boolean", "description": "是否仅核对信息暂不提交，默认 true。"},
            },
            "required": ["startTime", "endTime", "reason", "destination"],
            "additionalProperties": False,
        },
        "annotations": {"title": "发起请假 / 续假申请", **WRITE_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_zhxg_leave_action",
        "title": "销假 / 撤回 / 撤销 / 删草稿",
        "description": "执行请假后续操作：report_back=销假 / submit_draft=提交草稿 / withdraw=撤回请假 / cancel=撤销请假 / delete_draft=删草稿 / withdraw_report_back=撤回销假 / cancel_report_back=撤销销假。默认 dryRun=true 仅核对不执行，用户确认后传 dryRun=false 执行并返回流程通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": [
                        "report_back",
                        "submit_draft",
                        "withdraw",
                        "cancel",
                        "delete_draft",
                        "withdraw_report_back",
                        "cancel_report_back",
                    ],
                    "description": "要执行的操作类型。",
                },
                "leaveId": {"type": "string", "maxLength": 64, "description": "目标请假单 ID。"},
                "reportBackId": {"type": "string", "maxLength": 64, "description": "可选：销假单 ID（省略自动按请假单匹配）。"},
                "returnTime": {"type": "string", "pattern": DATETIME_RE, "description": "可选：销假时间 YYYY-MM-DD HH:MM（仅 report_back，省略取当前时间）。"},
                "saveDraft": {"type": "boolean", "description": "销假时是否仅存草稿，默认 false。"},
                "dryRun": {"type": "boolean", "description": "是否仅核对暂不执行，默认 true。"},
            },
            "required": ["action", "leaveId"],
            "additionalProperties": False,
        },
        "annotations": {"title": "销假 / 撤回 / 撤销 / 删草稿", **WRITE_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_lib_profile",
        "title": "图书借阅账户总览",
        "description": "自动单点登录图书借阅系统（findnjfu.libsp.cn），只读查询读者证状态、可借上限、当前在借数、欠费总额、违章数、借阅规则、书单及催还/到书通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "includeRules": {"type": "boolean", "description": "是否附带各分馆借阅规则，默认 true。"},
                "includeMessages": {"type": "boolean", "description": "是否附带图书馆催还/到书通知，默认 true。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "图书借阅账户总览", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_lib_loans",
        "title": "图书借阅记录与预约查询",
        "description": "只读查询图书借阅数据：current=当前在借与到期天数(默认) / history=历史借阅 / requests=预约与委托借书记录 / violations=违章记录。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {
                    "type": "string",
                    "enum": ["current", "history", "requests", "violations"],
                    "description": "查询类别，默认 current。",
                },
                "page": {"type": "integer", "minimum": 1, "maximum": 200, "description": "页码，默认 1。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "description": "每页条数，默认 20。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "图书借阅记录与预约查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_lib_search",
        "title": "馆藏检索 / 热门榜 / 新书通报",
        "description": "只读检索全校馆藏图书（含实时在架可借册数与索书号），或查看热门借阅榜（mode=hot）与新书通报（mode=new）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "mode": {"type": "string", "enum": ["search", "hot", "new"], "description": "search=馆藏检索(默认) / hot=热门借阅 / new=新书通报。"},
                "query": {"type": "string", "maxLength": 120, "description": "检索关键词（mode=search 时必填）。"},
                "field": {
                    "type": "string",
                    "enum": ["keyword", "title", "author", "isbn", "callNo", "subject", "publisher"],
                    "description": "检索字段，默认 keyword。",
                },
                "onlyOnShelf": {"type": "boolean", "description": "是否只看当前在架可借图书，默认 false。"},
                "sortBy": {"type": "string", "enum": ["relevance", "publishYear", "loanCount"], "description": "排序方式，默认 relevance。"},
                "page": {"type": "integer", "minimum": 1, "maximum": 100, "description": "页码，默认 1。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "每页条数，默认 10。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "馆藏检索 / 热门榜 / 新书通报", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_lib_book_detail",
        "title": "图书详情与实时在架复本",
        "description": "只读查询单本图书书目详情及全校全部实体复本实时状态（分馆/书库位置、索书号、条码、在架或借出应还日期）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "recordId": {"type": "integer", "minimum": 1, "description": "书目 recordId（来自 njfu_lib_search 或 njfu_lib_loans）。"},
                "holdingsLimit": {"type": "integer", "minimum": 1, "maximum": 100, "description": "最多返回复本条数，默认 50。"},
            },
            "required": ["recordId"],
            "additionalProperties": False,
        },
        "annotations": {"title": "图书详情与实时在架复本", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_lib_action",
        "title": "在线续借与取消预约",
        "description": "执行图书借阅操作：renew=在线续借在借图书（不传 loanIds 则续借全部） / cancel_request=取消预约或委托借书。默认 dryRun=true 仅核对不执行，用户确认后传 dryRun=false 执行。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {"type": "string", "enum": ["renew", "cancel_request"], "description": "操作类型。"},
                "loanIds": {
                    "type": "array",
                    "items": {"type": "integer", "minimum": 1},
                    "maxItems": 30,
                    "description": "可选：要续借的 loanId 列表（仅 renew，省略续借全部在借）。",
                },
                "requestId": {"type": "integer", "minimum": 1, "description": "预约/委托请求 ID（仅 cancel_request）。"},
                "dryRun": {"type": "boolean", "description": "是否仅核对暂不执行，默认 true。"},
            },
            "required": ["action"],
            "additionalProperties": False,
        },
        "annotations": {"title": "在线续借与取消预约", **WRITE_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_icard_summary",
        "title": "一卡通账户与收支汇总",
        "description": "自动单点登录一卡通管理系统（icard.njfu.edu.cn），只读查询电子账户余额、卡片状态（正常/挂失/冻结）、自动圈存设置、脱敏银行卡号及指定日期区间总收入/总支出。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "dateFrom": {"type": "string", "pattern": DATE_RE, "description": "统计起始日期 YYYY-MM-DD，默认本月 1 日。"},
                "dateTo": {"type": "string", "pattern": DATE_RE, "description": "统计截止日期 YYYY-MM-DD，默认今天。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "一卡通账户与收支汇总", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_icard_bills",
        "title": "一卡通账单流水明细",
        "description": "只读查询一卡通每一笔付款、充值与退款详情（金额、交易后余额、商户、支付方式、POS 位置、交易与生效时间、订单号与备注），同时返回区间总收入/支出。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "dateFrom": {"type": "string", "pattern": DATE_RE, "description": "起始日期 YYYY-MM-DD，默认近 30 天。"},
                "dateTo": {"type": "string", "pattern": DATE_RE, "description": "截止日期 YYYY-MM-DD，默认今天。"},
                "type": {"type": "string", "maxLength": 20, "description": "类型：all(默认)/consume(消费)/recharge(充值)/refund(退款)/qr(二维码支付) 或数字类型 ID。"},
                "page": {"type": "integer", "minimum": 1, "maximum": 200, "description": "页码，默认 1。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 100, "description": "每页条数，默认 20。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "一卡通账单流水明细", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_badminton_status",
        "title": "淮安羽毛球预约账户与记录",
        "description": "自动单点登录淮安校区羽毛球场馆预约（haymq.njfu.edu.cn），只读查询本周/今日配额、剩余取消次数、爽约封禁状态、官方规则、我的预约、我的候补及预约通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "page": {"type": "integer", "minimum": 1, "maximum": 100, "description": "预约列表页码，默认 1。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "预约列表条数，默认 20。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "淮安羽毛球预约账户与记录", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_badminton_grid",
        "title": "淮安羽毛球场馆空场查询",
        "description": "只读查询淮安校区羽毛球馆开放日期及指定日期各场地实时空场网格（默认只显示学生可约场地，支持 onlyAvailable=true 仅看空闲时段）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {"type": "string", "pattern": DATE_RE, "description": "日期 YYYY-MM-DD，省略查最近开放日。"},
                "courtId": {"type": "integer", "minimum": 1, "description": "可选：只看指定场地 ID。"},
                "onlyAvailable": {"type": "boolean", "description": "是否仅返回当前可约（AVAILABLE）时段，默认 false。"},
                "studentOnly": {"type": "boolean", "description": "是否过滤教工专属场地，默认 true。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "淮安羽毛球场馆空场查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_badminton_action",
        "title": "淮安羽毛球预约 / 取消 / 候补",
        "description": "执行淮安羽毛球场馆全流程操作：book=预约场地 / cancel=取消预约 / join_waitlist=加入候补 / cancel_waitlist=取消候补 / confirm_waitlist=确认候补 / read_notifications=通知全部已读。默认 dryRun=true 仅核对不执行，用户确认后传 dryRun=false 执行。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["book", "cancel", "join_waitlist", "cancel_waitlist", "confirm_waitlist", "read_notifications"],
                    "description": "操作类型。",
                },
                "courtId": {"type": "integer", "minimum": 1, "description": "场地 ID（book / join_waitlist 必填）。"},
                "date": {"type": "string", "pattern": DATE_RE, "description": "预约日期 YYYY-MM-DD（book / join_waitlist 必填）。"},
                "slots": {
                    "type": "array",
                    "items": {"type": "string", "maxLength": 20},
                    "maxItems": 4,
                    "description": "时段数组，如 [\"18:15-19:15\"]（book / join_waitlist 必填）。",
                },
                "bookingId": {"type": "integer", "minimum": 1, "description": "预约记录 ID（cancel 必填）。"},
                "waitlistId": {"type": "integer", "minimum": 1, "description": "候补记录 ID（cancel_waitlist / confirm_waitlist 必填）。"},
                "dryRun": {"type": "boolean", "description": "是否仅核对暂不执行，默认 true。"},
            },
            "required": ["action"],
            "additionalProperties": False,
        },
        "annotations": {"title": "淮安羽毛球预约 / 取消 / 候补", **WRITE_ACT_ANNOTATIONS},
    },
    {
        "name": "njfu_bus_schedules",
        "title": "白马班车时刻表与座位查询",
        "description": "自动单点登录白马班车预约（apaas.njfu.edu.cn/app/139），只读查询指定日期双向（新庄到白马/白马到新庄）可约发车时间；mode=friday_free 时同时返回周五免费班车全部座位号。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "mode": {"type": "string", "enum": ["regular", "friday_free"], "description": "regular=常规学生乘坐预约(默认) / friday_free=周五免费乘坐预约。"},
                "date": {"type": "string", "pattern": DATE_RE, "description": "乘车日期 YYYY-MM-DD，默认今天。"},
                "direction": {"type": "string", "enum": list(BUS_DIRECTIONS), "description": "可选：班次方向（新庄到白马 / 白马到新庄），省略查双向。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "白马班车时刻表与座位查询", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_bus_records",
        "title": "白马班车预约记录与流程待办",
        "description": "只读查询本人白马班车预约记录（常规/周五免费）及流程中心全视图（待办 todo、我发起 start、我处理 handle、抄送 cc 与未读数）；传 instanceId 可查审批流日志。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "scope": {
                    "type": "string",
                    "enum": ["all", "regular", "friday_free", "todo", "start", "handle", "cc"],
                    "description": "查询范围，默认 all（汇总全部）。",
                },
                "page": {"type": "integer", "minimum": 1, "maximum": 100, "description": "页码，默认 1。"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 50, "description": "每页条数，默认 20。"},
                "instanceId": {"type": "string", "maxLength": 64, "description": "可选：查询指定审批流程实例的节点日志。"},
            },
            "additionalProperties": False,
        },
        "annotations": {"title": "白马班车预约记录与流程待办", **READ_ONLY_ANNOTATIONS},
    },
    {
        "name": "njfu_bus_action",
        "title": "白马班车预约 / 周五免费预约 / 取消",
        "description": "执行白马班车预约全流程：book_regular=常规学生班车预约 / book_friday_free=周五免费班车预约（含选座与审批流） / cancel=取消预约。默认 dryRun=true 仅核对不提交，用户确认后传 dryRun=false 提交。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {"type": "string", "enum": ["book_regular", "book_friday_free", "cancel"], "description": "操作类型。"},
                "date": {"type": "string", "pattern": DATE_RE, "description": "乘车日期 YYYY-MM-DD（预约时必填；friday_free 须为周五）。"},
                "direction": {"type": "string", "enum": list(BUS_DIRECTIONS), "description": "班次方向：新庄到白马 / 白马到新庄（预约时必填）。"},
                "departureTime": {"type": "string", "maxLength": 20, "description": "发车时间，如 16:30（预约时必填，可先查 njfu_bus_schedules）。"},
                "phone": {"type": "string", "maxLength": 24, "description": "可选：手机号，省略自动从校园档案联动获取。"},
                "seatNo": {"type": "string", "maxLength": 8, "description": "座位号如 01-46（book_friday_free 必填）。"},
                "reason": {"type": "string", "maxLength": 300, "description": "申请理由（book_friday_free 必填）。"},
                "feedback": {"type": "string", "maxLength": 300, "description": "可选：意见反馈（仅 book_regular）。"},
                "recordId": {"type": "string", "maxLength": 64, "description": "预约记录 ID（cancel 必填）。"},
                "mode": {"type": "string", "enum": ["regular", "friday_free"], "description": "取消时指定所属表单类型，默认 regular。"},
                "dryRun": {"type": "boolean", "description": "是否仅核对暂不提交，默认 true。"},
            },
            "required": ["action"],
            "additionalProperties": False,
        },
        "annotations": {"title": "白马班车预约 / 周五免费预约 / 取消", **WRITE_ACT_ANNOTATIONS},
    },
]

TOOL_BY_NAME: dict[str, dict[str, Any]] = {t["name"]: t for t in TOOLS}


def _validate_value(val: Any, schema: dict[str, Any], path: str, errs: list[str]) -> None:
    stype = schema.get("type")
    if stype == "string":
        if not isinstance(val, str):
            errs.append(f"{path} 须为字符串")
            return
        if CONTROL_RE.search(val):
            errs.append(f"{path} 含非法控制字符")
        if "maxLength" in schema and len(val) > schema["maxLength"]:
            errs.append(f"{path} 长度超限（最大 {schema['maxLength']}）")
        if "enum" in schema and val not in schema["enum"]:
            errs.append(f"{path} 仅支持 {' / '.join(schema['enum'])}")
        if "pattern" in schema and not re.match(schema["pattern"], val):
            errs.append(f"{path} 格式不合法")
    elif stype == "integer":
        if isinstance(val, bool) or not isinstance(val, int):
            errs.append(f"{path} 须为整数")
            return
        if "minimum" in schema and val < schema["minimum"]:
            errs.append(f"{path} 不能小于 {schema['minimum']}")
        if "maximum" in schema and val > schema["maximum"]:
            errs.append(f"{path} 不能大于 {schema['maximum']}")
    elif stype == "boolean":
        if not isinstance(val, bool):
            errs.append(f"{path} 须为布尔值")
    elif stype == "array":
        if not isinstance(val, list):
            errs.append(f"{path} 须为数组")
            return
        if "maxItems" in schema and len(val) > schema["maxItems"]:
            errs.append(f"{path} 元素过多（最多 {schema['maxItems']}）")
        item_schema = schema.get("items")
        if item_schema:
            for idx, elem in enumerate(val):
                _validate_value(elem, item_schema, f"{path}[{idx}]", errs)


def validate_tool_args(tool: dict[str, Any], args: Any) -> dict[str, Any]:
    if not isinstance(args, dict):
        raise InvalidArgumentError("arguments 须为 JSON 对象")
    schema = tool["inputSchema"]
    props = schema.get("properties") or {}
    errs: list[str] = []

    for req in schema.get("required") or ():
        if req not in args or args[req] is None:
            errs.append(f"缺少必填参数 {req}")
    for k, v in args.items():
        if k not in props:
            errs.append(f"未知参数 {k}")
            continue
        if v is None:
            continue
        _validate_value(v, props[k], k, errs)
    if errs:
        raise InvalidArgumentError("参数无效：" + "；".join(errs))

    name = tool["name"]
    if name == "njfu_jw_page" and "path" in args:
        validate_safe_jwxt_path(args["path"])
    elif name == "njfu_login_begin":
        has_u = bool(args.get("studentNo"))
        has_p = bool(args.get("password"))
        if has_u != has_p:
            raise InvalidArgumentError("studentNo 与 password 必须同时提供或同时省略")
    elif name == "njfu_jw_classrooms":
        has_wd = args.get("weekday") is not None
        has_sl = args.get("slot") is not None
        if has_wd != has_sl:
            raise InvalidArgumentError("weekday 与 slot 必须同时提供或同时省略")
    elif name == "njfu_jw_lookup_schedule" and not str(args.get("query") or "").strip():
        raise InvalidArgumentError("query 不能为空白")
    elif name == "njfu_lib_search" and (args.get("mode") or "search") == "search" and not str(args.get("query") or "").strip():
        raise InvalidArgumentError("mode=search 时 query 不能为空")
    elif name == "njfu_lib_action" and args.get("action") == "cancel_request" and args.get("requestId") is None:
        raise InvalidArgumentError("action=cancel_request 时必须提供 requestId")
    elif name == "njfu_badminton_action":
        act = args.get("action")
        if act in ("book", "join_waitlist") and not (args.get("courtId") and args.get("date") and args.get("slots")):
            raise InvalidArgumentError(f"action={act} 时必须提供 courtId、date 与 slots")
        if act == "cancel" and args.get("bookingId") is None:
            raise InvalidArgumentError("action=cancel 时必须提供 bookingId")
        if act in ("cancel_waitlist", "confirm_waitlist") and args.get("waitlistId") is None:
            raise InvalidArgumentError(f"action={act} 时必须提供 waitlistId")
    elif name == "njfu_bus_action":
        act = args.get("action")
        if act in ("book_regular", "book_friday_free") and not (args.get("date") and args.get("direction") and args.get("departureTime")):
            raise InvalidArgumentError(f"action={act} 时必须提供 date、direction 与 departureTime")
        if act == "book_friday_free" and not (args.get("seatNo") and str(args.get("reason") or "").strip()):
            raise InvalidArgumentError("action=book_friday_free 时必须提供 seatNo 与 reason")
        if act == "cancel" and not str(args.get("recordId") or "").strip():
            raise InvalidArgumentError("action=cancel 时必须提供 recordId")

    return args


class CampusService:
    """南京林业大学校园统一服务门面。"""

    def __init__(
        self,
        *,
        paths: Optional[ConfigPaths] = None,
        auth: Optional[UiaAuthManager] = None,
        jwxt: Optional[JwxtAdapter] = None,
        ehall: Optional[EhallAdapter] = None,
        zhxg: Optional[ZhxgAdapter] = None,
        library: Optional[LibraryAdapter] = None,
        icard: Optional[IcardAdapter] = None,
        badminton: Optional[BadmintonAdapter] = None,
        bus: Optional[BusAdapter] = None,
    ) -> None:
        self.paths = paths or get_paths()
        self.auth = auth or UiaAuthManager(self.paths)
        self.jwxt = jwxt or JwxtAdapter(self.auth)
        self.ehall = ehall or EhallAdapter(self.auth)
        self.zhxg = zhxg or ZhxgAdapter(self.auth)
        self.library = library or LibraryAdapter(self.auth)
        self.icard = icard or IcardAdapter(self.auth)
        self.badminton = badminton or BadmintonAdapter(self.auth)
        self.bus = bus or BusAdapter(self.auth)
        self._dispatch: dict[str, Callable[[dict[str, Any]], dict[str, Any]]] = {
            "njfu_status": self._tool_status,
            "njfu_login_begin": self._tool_login_begin,
            "njfu_login_verify": self._tool_login_verify,
            "njfu_refresh_login": self._tool_refresh_login,
            "njfu_jw_calendar": self._tool_jw_calendar,
            "njfu_jw_schedule": self._tool_jw_schedule,
            "njfu_jw_lookup_schedule": self._tool_jw_lookup_schedule,
            "njfu_jw_classrooms": self._tool_jw_classrooms,
            "njfu_jw_grades": self._tool_jw_grades,
            "njfu_jw_exams": self._tool_jw_exams,
            "njfu_jw_profile": self._tool_jw_profile,
            "njfu_jw_plan": self._tool_jw_plan,
            "njfu_jw_selection": self._tool_jw_selection,
            "njfu_jw_certificates": self._tool_jw_certificates,
            "njfu_jw_modules": self._tool_jw_modules,
            "njfu_jw_page": self._tool_jw_page,
            "njfu_ehall_card": self._tool_ehall_card,
            "njfu_ehall_notices": self._tool_ehall_notices,
            "njfu_zhxg_leave_list": self._tool_zhxg_leave_list,
            "njfu_zhxg_leave_detail": self._tool_zhxg_leave_detail,
            "njfu_zhxg_leave_notifications": self._tool_zhxg_leave_notifications,
            "njfu_zhxg_leave_apply": self._tool_zhxg_leave_apply,
            "njfu_zhxg_leave_action": self._tool_zhxg_leave_action,
            "njfu_lib_profile": self._tool_lib_profile,
            "njfu_lib_loans": self._tool_lib_loans,
            "njfu_lib_search": self._tool_lib_search,
            "njfu_lib_book_detail": self._tool_lib_book_detail,
            "njfu_lib_action": self._tool_lib_action,
            "njfu_icard_summary": self._tool_icard_summary,
            "njfu_icard_bills": self._tool_icard_bills,
            "njfu_badminton_status": self._tool_badminton_status,
            "njfu_badminton_grid": self._tool_badminton_grid,
            "njfu_badminton_action": self._tool_badminton_action,
            "njfu_bus_schedules": self._tool_bus_schedules,
            "njfu_bus_records": self._tool_bus_records,
            "njfu_bus_action": self._tool_bus_action,
        }

    def list_tools(self) -> list[dict[str, Any]]:
        return TOOLS

    def call(self, name: str, raw_args: Any = None) -> dict[str, Any]:
        tool = TOOL_BY_NAME.get(name)
        if not tool:
            raise InvalidArgumentError(f"未知工具：{name}")
        args = validate_tool_args(tool, {} if raw_args is None else raw_args)
        return self._dispatch[name](args)

    def probe_systems(self) -> dict[str, Any]:
        return self.ehall.probe_systems()

    def interactive_login(self, *, service: str = JWXT_SERVICE) -> dict[str, Any]:
        return self.auth.interactive_login(service=service)

    @staticmethod
    def _resolve_service_url(key: Optional[str]) -> str:
        if key == "ehall":
            return EHALL_SERVICE
        if key == "zhxg":
            return ZHXG_SERVICE
        return JWXT_SERVICE

    def _tool_status(self, args: dict[str, Any]) -> dict[str, Any]:
        out = inspect_local_status(self.paths)
        out.update(
            {
                "source": "local",
                "fetchedAt": utc_local_now_iso(),
                "server": {
                    "name": SERVER_NAME,
                    "version": __version__,
                    "python": platform.python_version(),
                    "platform": f"{platform.system().lower()}-{platform.machine()}",
                },
            }
        )
        if args.get("probe"):
            out["probe"] = self.ehall.probe_systems()
        return out

    def _tool_login_begin(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.auth.login_begin(
            student_no=args.get("studentNo"),
            password=args.get("password"),
            service=self._resolve_service_url(args.get("service")),
            send_sms=True if args.get("sendSms") is None else bool(args.get("sendSms")),
        )

    def _tool_login_verify(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.auth.login_verify(
            code=str(args["code"]),
            trust_device=True if args.get("trustDevice") is None else bool(args.get("trustDevice")),
        )

    def _tool_refresh_login(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.auth.refresh_login(
            force=bool(args.get("force")),
            service=self._resolve_service_url(args.get("service")),
        )

    def _tool_jw_calendar(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_calendar(semester=args.get("semester"))

    def _tool_jw_schedule(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_schedule(
            weeks=args.get("weeks"),
            semester=args.get("semester"),
            fmt=args.get("format") or "text",
        )

    def _tool_jw_lookup_schedule(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.lookup_schedule(
            kind=str(args["kind"]),
            query=str(args["query"]),
            semester=args.get("semester"),
            week=args.get("week"),
        )

    def _tool_jw_classrooms(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_classrooms(
            week=int(args["week"]),
            semester=args.get("semester"),
            campus=args.get("campus") or "",
            match=args.get("match") or "",
            weekday=args.get("weekday"),
            slot=args.get("slot"),
        )

    def _tool_jw_grades(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_grades(
            kind=args.get("kind") or "course",
            semester=args.get("semester") or "",
            course=args.get("course") or "",
            display_mode=args.get("displayMode") or "all",
            only_failed=bool(args.get("onlyFailed")),
            include_makeup=bool(args.get("includeMakeup")),
        )

    def _tool_jw_exams(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_exams(
            semester=args.get("semester"),
            exam_name=args.get("examName") or "",
            term_type=args.get("termType") or "",
        )

    def _tool_jw_profile(self, _args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_profile()

    def _tool_jw_plan(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_plan(
            kind=args.get("kind") or "execution",
            semester=args.get("semester"),
            years=int(args.get("years") or 4),
            start_year=args.get("startYear"),
            detail=bool(args.get("detail")),
        )

    def _tool_jw_selection(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_selection(kind=args.get("kind") or "result", semester=args.get("semester"))

    def _tool_jw_certificates(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_certificates(mode=args.get("mode") or "history")

    def _tool_jw_modules(self, _args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.get_modules()

    def _tool_jw_page(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.jwxt.fetch_readonly_page(path=str(args["path"]))

    def _tool_ehall_card(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.ehall.get_card_balance(include_summary=bool(args.get("includeSummary")))

    def _tool_ehall_notices(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.ehall.get_notices(
            scope=args.get("scope") or "dept",
            site=args.get("site") or "",
            column=args.get("column") or "",
            limit=int(args.get("limit") or 10),
        )

    def _tool_zhxg_leave_list(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.zhxg.list_leaves(
            status=args.get("status") or "all",
            page=int(args.get("page") or 1),
            page_size=int(args.get("pageSize") or 20),
            include_notifications=True if args.get("includeNotifications") is None else bool(args.get("includeNotifications")),
        )

    def _tool_zhxg_leave_detail(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.zhxg.get_leave_detail(
            leave_id=str(args["leaveId"]),
            include_report_back=True if args.get("includeReportBack") is None else bool(args.get("includeReportBack")),
            include_notifications=True if args.get("includeNotifications") is None else bool(args.get("includeNotifications")),
        )

    def _tool_zhxg_leave_notifications(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.zhxg.get_leave_notifications(
            limit=int(args.get("limit") or 20),
            only_unread=bool(args.get("onlyUnread")),
            leave_id=args.get("leaveId") or "",
            notification_id=args.get("notificationId") or "",
        )

    def _tool_zhxg_leave_apply(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.zhxg.apply_leave(
            start_time=str(args["startTime"]),
            end_time=str(args["endTime"]),
            reason=str(args["reason"]),
            destination=str(args["destination"]),
            category=args.get("category") or "事假",
            phone=args.get("phone") or "",
            parent_notified=True if args.get("parentNotified") is None else bool(args.get("parentNotified")),
            leave_type_code=args.get("leaveTypeCode") or "",
            extend_leave_id=args.get("extendLeaveId") or "",
            save_draft=bool(args.get("saveDraft")),
            dry_run=True if args.get("dryRun") is None else bool(args.get("dryRun")),
        )

    def _tool_zhxg_leave_action(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.zhxg.leave_action(
            action=str(args["action"]),
            leave_id=str(args["leaveId"]),
            report_back_id=args.get("reportBackId") or "",
            return_time=args.get("returnTime") or "",
            save_draft=bool(args.get("saveDraft")),
            dry_run=True if args.get("dryRun") is None else bool(args.get("dryRun")),
        )

    def _tool_lib_profile(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.library.get_profile(
            include_rules=True if args.get("includeRules") is None else bool(args.get("includeRules")),
            include_messages=True if args.get("includeMessages") is None else bool(args.get("includeMessages")),
        )

    def _tool_lib_loans(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.library.get_loans(
            kind=args.get("kind") or "current",
            page=int(args.get("page") or 1),
            limit=int(args.get("limit") or 20),
        )

    def _tool_lib_search(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.library.search_books(
            mode=args.get("mode") or "search",
            query=args.get("query") or "",
            field=args.get("field") or "keyword",
            only_on_shelf=bool(args.get("onlyOnShelf")),
            sort_by=args.get("sortBy") or "relevance",
            page=int(args.get("page") or 1),
            limit=int(args.get("limit") or 10),
        )

    def _tool_lib_book_detail(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.library.get_book_detail(
            record_id=int(args["recordId"]),
            holdings_limit=int(args.get("holdingsLimit") or 50),
        )

    def _tool_lib_action(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.library.library_action(
            action=str(args["action"]),
            loan_ids=[int(x) for x in args["loanIds"]] if args.get("loanIds") is not None else None,
            request_id=int(args["requestId"]) if args.get("requestId") is not None else None,
            dry_run=True if args.get("dryRun") is None else bool(args.get("dryRun")),
        )

    def _tool_icard_summary(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.icard.get_summary(
            date_from=args.get("dateFrom") or "",
            date_to=args.get("dateTo") or "",
        )

    def _tool_icard_bills(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.icard.get_bills(
            date_from=args.get("dateFrom") or "",
            date_to=args.get("dateTo") or "",
            bill_type=args.get("type") or "all",
            page=int(args.get("page") or 1),
            limit=int(args.get("limit") or 20),
        )

    def _tool_badminton_status(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.badminton.get_status(
            page=int(args.get("page") or 1),
            limit=int(args.get("limit") or 20),
        )

    def _tool_badminton_grid(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.badminton.get_grid(
            date=args.get("date") or "",
            court_id=int(args["courtId"]) if args.get("courtId") is not None else None,
            only_available=bool(args.get("onlyAvailable")),
            student_only=True if args.get("studentOnly") is None else bool(args.get("studentOnly")),
        )

    def _tool_badminton_action(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.badminton.booking_action(
            action=str(args["action"]),
            court_id=int(args["courtId"]) if args.get("courtId") is not None else None,
            date=args.get("date") or "",
            slots=args.get("slots"),
            booking_id=int(args["bookingId"]) if args.get("bookingId") is not None else None,
            waitlist_id=int(args["waitlistId"]) if args.get("waitlistId") is not None else None,
            dry_run=True if args.get("dryRun") is None else bool(args.get("dryRun")),
        )

    def _tool_bus_schedules(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.bus.get_schedules(
            mode=args.get("mode") or "regular",
            date=args.get("date") or "",
            direction=args.get("direction") or "",
        )

    def _tool_bus_records(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.bus.get_records(
            scope=args.get("scope") or "all",
            page=int(args.get("page") or 1),
            limit=int(args.get("limit") or 20),
            instance_id=args.get("instanceId") or "",
        )

    def _tool_bus_action(self, args: dict[str, Any]) -> dict[str, Any]:
        return self.bus.bus_action(
            action=str(args["action"]),
            date=args.get("date") or "",
            direction=args.get("direction") or "",
            departure_time=args.get("departureTime") or "",
            phone=args.get("phone") or "",
            seat_no=args.get("seatNo") or "",
            reason=args.get("reason") or "",
            feedback=args.get("feedback") or "",
            record_id=args.get("recordId") or "",
            mode=args.get("mode") or "regular",
            dry_run=True if args.get("dryRun") is None else bool(args.get("dryRun")),
        )
