# `njfu-mcp` 全部 36 个工具参数速查

标 `*` 表示必填参数；所有日期格式为 `YYYY-MM-DD`，日期时间格式为 `YYYY-MM-DD HH:MM`，学年学期格式为 `YYYY-YYYY-[1|2|3]`（例如 `2026-2027-1`）。

## 1. 诊断与认证（4 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_status` | `probe(bool)` | 离线检查本机凭据权限与熔断状态；`probe=true` 顺带探测公开入口连通性 |
| `njfu_login_begin` | `studentNo(str)`, `password(str)`, `service(jwxt\|ehall\|zhxg)`, `sendSms(bool)` | 登录统一认证（可选写入本机 `0600` 凭据）；新设备触发双因子时自动发短信 |
| `njfu_login_verify` | `code*(str)`, `trustDevice(bool)` | 提交 6 位短信验证码，默认自动绑定可信设备 |
| `njfu_refresh_login` | `force(bool)`, `service(jwxt\|ehall\|zhxg)` | 复用 TGC 换票续期；`force=true` 强制重登 |

## 2. 教务系统 · 只读（12 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_jw_calendar` | `semester(str)` | 教学周历：开学日期、各教学周 ISO 日期及当前教学周 `currentWeek` |
| `njfu_jw_schedule` | `weeks(int[])`, `semester(str)`, `format(text\|json)` | 个人学期理论课表（含精确节次与单双周） |
| `njfu_jw_lookup_schedule` | `kind*(class\|teacher\|course)`, `query*(str)`, `semester(str)`, `week(int)` | 班级 / 教师 / 课程课表查询 |
| `njfu_jw_classrooms` | `week*(int)`, `semester(str)`, `campus(str)`, `match(str)`, `weekday(1-7)`, `slot(0102\|0304\|0506\|0708\|091011)` | 教室占用与空闲教室查询（同时传 `weekday` 和 `slot` 返回空闲列表） |
| `njfu_jw_grades` | `kind(course\|level\|recognition\|policy\|bonus)`, `semester(str)`, `course(str)`, `displayMode(all\|max)`, `onlyFailed(bool)`, `includeMakeup(bool)` | 课程成绩 / 等级考试 / 成绩认定 / 形势与政策 / 发展因素加分 |
| `njfu_jw_exams` | `semester(str)`, `examName(str)`, `termType(期初\|期中\|期末\|1\|2\|3)` | 考试安排（自动汇总学期全部考试批次、考场与座位号） |
| `njfu_jw_profile` | 无 | 学籍卡片（敏感信息自动脱敏） |
| `njfu_jw_plan` | `kind(execution\|completion\|progress)`, `semester(str)`, `years(int)`, `startYear(int)`, `detail(bool)` | 执行计划 / 培养方案及学分完成情况 / 教学进程 |
| `njfu_jw_selection` | `kind(result\|preselect)`, `semester(str)` | 选课结果查询 / 学生预选查询 |
| `njfu_jw_certificates` | `mode(history\|types)` | 可信证明历史生成记录 / 支持生成的证明类型 |
| `njfu_jw_modules` | 无 | 当前账号可用的全部教务菜单及路径 |
| `njfu_jw_page` | `path*(str)` | 受限只读抓取 `/jsxsd/` 站内查询页 |

## 3. 融合门户（2 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_ehall_card` | `includeSummary(bool)` | 一卡通余额速查；`includeSummary=true` 附带图书在借数与当前教学周 |
| `njfu_ehall_notices` | `scope(dept\|school\|columns)`, `site(str)`, `column(str)`, `limit(int)` | 所属学院通知公告 / 南林要闻 / 列出全校可查站点栏目 |

## 4. 智慧学工 · 请假全流程（5 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_zhxg_leave_list` | `status(all\|pending\|approved\|rejected\|draft\|unreported)`, `page(int)`, `pageSize(int)`, `includeNotifications(bool)` | 查询「我的请假」与关联销假记录，默认附带未读数与近期流程通知 |
| `njfu_zhxg_leave_detail` | `leaveId*(str)`, `includeReportBack(bool)`, `includeNotifications(bool)` | 单条请假详情、服务端审批流程日志、销假状态及关联通知 |
| `njfu_zhxg_leave_notifications` | `limit(int)`, `onlyUnread(bool)`, `leaveId(str)`, `notificationId(str)` | 请假/销假各环节系统通知；传 `notificationId` 读原文 |
| `njfu_zhxg_leave_apply` | `startTime*(str)`, `endTime*(str)`, `reason*(str)`, `destination*(str)`, `category(事假\|病假\|因公\|其他\|1\|2\|3\|4)`, `phone(str)`, `parentNotified(bool)`, `leaveTypeCode(str)`, `extendLeaveId(str)`, `saveDraft(bool)`, `dryRun(bool=true)` | 发起请假或续假；默认 `dryRun=true` 仅核对不提交，用户确认后传 `dryRun=false` 提交 |
| `njfu_zhxg_leave_action` | `action*(report_back\|submit_draft\|withdraw\|cancel\|delete_draft\|withdraw_report_back\|cancel_report_back)`, `leaveId*(str)`, `reportBackId(str)`, `returnTime(str)`, `saveDraft(bool)`, `dryRun(bool=true)` | 销假、提交草稿、撤回/撤销请假或销假、删草稿；默认 `dryRun=true` |

## 5. 图书借阅系统（5 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_lib_profile` | `includeRules(bool)`, `includeMessages(bool)` | 读者证状态、可借上限、欠费、违章、借阅规则、书单与消息 |
| `njfu_lib_loans` | `kind(current\|history\|requests\|violations)`, `page(int)`, `limit(int)` | 当前在借 / 借阅历史 / 预约与委托 / 违章记录 |
| `njfu_lib_search` | `mode(search\|hot\|new)`, `query(str)`, `field(keyword\|title\|author\|isbn\|callNo\|subject\|publisher)`, `onlyOnShelf(bool)`, `sortBy(relevance\|publishYear\|loanCount)`, `page(int)`, `limit(int)` | 馆藏检索（含实时在架册数）、热门借阅榜与新书通报 |
| `njfu_lib_book_detail` | `recordId*(int)`, `holdingsLimit(int)` | 单本图书详情与全校实体复本实时馆藏位置、索书号、应还日期 |
| `njfu_lib_action` | `action*(renew\|cancel_request)`, `loanIds(int[])`, `requestId(int)`, `dryRun(bool=true)` | 在线续借（不传 `loanIds` 续借全部）或取消预约/委托；默认 `dryRun=true` |

## 6. 一卡通管理（2 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_icard_summary` | `dateFrom(str)`, `dateTo(str)` | 电子账户余额、卡片状态、自动圈存、脱敏银行卡与区间收支汇总 |
| `njfu_icard_bills` | `dateFrom(str)`, `dateTo(str)`, `type(str)`, `page(int)`, `limit(int)` | 付款/充值/退款流水明细（金额、余额、商户、支付方式、位置、时间、订单号） |

## 7. 淮安羽毛球预约（3 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_badminton_status` | `page(int)`, `limit(int)` | 本周/今日配额、剩余取消次数、封禁状态、规则、我的预约、候补与通知 |
| `njfu_badminton_grid` | `date(str)`, `courtId(int)`, `onlyAvailable(bool)`, `studentOnly(bool)` | 开放日期与各场地实时空场网格（默认仅看学生可约场地） |
| `njfu_badminton_action` | `action*(book\|cancel\|join_waitlist\|cancel_waitlist\|confirm_waitlist\|read_notifications)`, `courtId(int)`, `date(str)`, `slots(array)`, `bookingId(int)`, `waitlistId(int)`, `dryRun(bool=true)` | 预约、取消、候补与通知已读；默认 `dryRun=true` |

## 8. 白马班车预约（3 个）

| 工具名 | 参数 | 说明 |
| :--- | :--- | :--- |
| `njfu_bus_schedules` | `mode(regular\|friday_free)`, `date(str)`, `direction(新庄到白马\|白马到新庄)` | 双向可约发车时间；`mode=friday_free` 同时返回周五免费班车全部座位号 |
| `njfu_bus_records` | `scope(all\|regular\|friday_free\|todo\|start\|handle\|cc)`, `page(int)`, `limit(int)`, `instanceId(str)` | 预约记录与流程待办/我发起/我处理/抄送；传 `instanceId` 查审批流日志 |
| `njfu_bus_action` | `action*(book_regular\|book_friday_free\|cancel)`, `date(str)`, `direction(新庄到白马\|白马到新庄)`, `departureTime(str)`, `phone(str)`, `seatNo(str)`, `reason(str)`, `feedback(str)`, `recordId(str)`, `mode(regular\|friday_free)`, `dryRun(bool=true)` | 常规预约、周五免费预约（含选座与审批流）或取消预约；默认 `dryRun=true` |
