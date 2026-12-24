package com.njfu.schedule

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val campuses = mapOf("xz" to "新庄", "bm" to "白马", "ha" to "淮安")
internal val campusSlots = linkedMapOf("0102" to "1–2", "0304" to "3–4", "0506" to "5–6",
    "0708" to "7–8", "091011" to "9–11")

// Only these read actions can be selected by their public tool names. Parameters
// are still parsed locally, never passed through from model text or pasted JSON.
internal val campusToolNames = mapOf(
    "njfu_lib_book_detail" to "bookDetail", "njfu_zhxg_leave_detail" to "leaveDetail",
    "njfu_jw_profile" to "profile", "njfu_jw_plan" to "plan", "njfu_jw_certificates" to "certificates",
    "njfu_jw_lookup_schedule" to "lookup", "njfu_icard_summary" to "summary", "njfu_lib_profile" to "reader",
    "njfu_bus_records" to "rides", "njfu_badminton_status" to "bookings",
    "njfu_zhxg_leave_notifications" to "leaveNews",
    "njfu_jw_exams" to "exams", "njfu_jw_grades" to "grades", "njfu_jw_selection" to "selection",
    "njfu_jw_schedule" to "schedule", "njfu_jw_classrooms" to "rooms", "njfu_jw_calendar" to "week",
    "njfu_ehall_card" to "balance", "njfu_ehall_notices" to "notices", "njfu_icard_bills" to "bills",
    "njfu_lib_loans" to "loans", "njfu_lib_search" to "books", "njfu_bus_schedules" to "bus",
    "njfu_badminton_grid" to "courts", "njfu_zhxg_leave_list" to "leave", "njfu_status" to "status")

internal val campusExamples = linkedMapOf(
    "教务" to listOf("明天有什么课", "教务课表", "考试安排", "选课结果", "查成绩", "四六级成绩", "第几周", "空教室"),
    "学业" to listOf("学籍信息", "培养方案", "证明申请记录", "课程课表 高等数学"),
    "校园生活" to listOf("一卡通余额", "消费账单", "本月消费统计", "剩余电量", "电费缴费记录", "校园地图"),
    "图书馆" to listOf("读者证状态", "借了哪些书", "找书 森林生态学", "馆藏详情 森林生态学"),
    "出行与运动" to listOf("班车时间", "班车预约记录", "羽毛球空场", "羽毛球预约状态"),
    "消息与服务" to listOf("学校通知", "学院通知", "请假进度", "请假详情", "请假通知", "本地服务自检")
)
internal val campusHelp = "我能查课表、成绩和考试安排。登录校园账号后，手机通过 njfu-mcp 查询，结果不会发给模型。\n\n" +
    campusExamples.entries.joinToString("\n\n") { (group, examples) -> group + " · " + examples.joinToString("、") } +
    "\n\n还可以输入「教师课表 姓名」或「班级课表 班级名」。点「校园办理」可请假、销假、续借图书、约班车或羽毛球。核对后须本人确认。缴费请在学校页面完成。"

private fun asksCapabilities(q: String): Boolean {
    val s = q.lowercase().replace(Regex("""[\s，。！？,.?!、：:]+"""), "")
    return s in setOf("help","帮助","功能","功能列表","功能清单","全部功能","工具列表","你会什么","你能干嘛",
        "ninengganshenme","ninengzuoshenme","ninengchashenme","nihuishenme","whatcanyoudo","njfu-mcp功能") ||
        Regex("""(能|可以|会)(帮我|为我|帮忙)?(干|做|查|查询)(些|点)?什么(事|事情|功能)?[呢吗呀啊]?$|有哪些功能|支持哪些(功能|查询)|你有什么(功能|能力)""").containsMatchIn(s)
}

internal fun isStudyAdvice(question: String): Boolean =
    Regex("复习|备考|学习计划|学习方法|如何提高|怎么提高|如何准备|怎么算|怎么计算|帮我写|帮我解释").containsMatchIn(question) &&
        !Regex("查一下|帮我查|查询我的|我的考试安排|我的成绩|我的课表").containsMatchIn(question)

internal fun defaultSlot(campus: String, time: LocalTime = LocalTime.now()): String =
    campusSlots.keys.firstOrNull {
        time < LocalTime.parse(CampusTimes.times(campus).getValue(it.takeLast(2).toInt()).second)
    } ?: "091011"

internal data class CampusQuery(
    val action: String, val date: LocalDate, val campus: String, val slot: String,
    val keyword: String = "", val days: Int = 30, val level: Boolean = false, val school: Boolean = false,
    val reply: String = ""
) {
    fun json(today: LocalDate) = JsonObject().apply {
        addProperty("action", action)
        addProperty("today", today.toString())
        addProperty("date", date.toString())
        addProperty("campus", campuses.getValue(campus))
        addProperty("slot", slot)
        addProperty("keyword", keyword.take(50))
        addProperty("days", days)
        addProperty("level", level)
        addProperty("school", school)
    }
}

internal fun planCampusQuery(
    question: String, base: CampusQuery, today: LocalDate, previous: CampusQuery? = null
): CampusQuery {
    val q = question.trim().replace("星期", "周")
    fun has(vararg words: String) = words.any { q.contains(it) }
    val follow = previous != null && q.length <= 14 && has("呢", "换成", "改成", "再查")
    val initial = previous?.takeIf { follow } ?: base
    val campus = campuses.entries.firstOrNull { q.contains(it.value) }?.key ?: initial.campus
    val weekday = Regex("([下本这]?)周([一二三四五六日天])").find(q)
    val date = when {
        has("后天") -> today.plusDays(2)
        has("明天", "明早", "明晚", "明午") -> today.plusDays(1)
        has("今天", "今晚", "今早") -> today
        weekday != null -> {
            val day = "一二三四五六日".indexOf(weekday.groupValues[2].replace("天", "日")) + 1
            val diff = day - today.dayOfWeek.value
            today.plusDays(diff.toLong() + if (weekday.groupValues[1] == "下" ||
                (weekday.groupValues[1].isEmpty() && diff < 0)) 7 else 0)
        }
        else -> initial.date
    }
    val period = Regex("""(\d{1,2})(?:\s*[-~至到、–]\s*\d+)?\s*节""").find(q)?.groupValues?.get(1)?.toInt()
    val slot = when {
        period != null -> campusSlots.keys.find { period in it.take(2).toInt()..it.takeLast(2).toInt() } ?: ""
        has("晚") -> "091011"
        has("下午") -> "0506"
        has("早", "上午") -> "0102"
        date != initial.date -> "0102"
        else -> initial.slot
    }
    val tool = Regex("""(?<![a-z0-9_])njfu_[a-z_]+(?![a-z0-9_])""",RegexOption.IGNORE_CASE).find(q)?.value?.lowercase()
    val lookup = Regex("(教师|老师|班级|课程)课表").find(q)
    val action = when {
        asksCapabilities(q) -> "capabilities"
        tool in setOf("njfu_login_begin","njfu_login_verify") -> "account"
        tool != null && campusTasks.any { it.tool == tool } -> "write"
        q in listOf("校园办理","办理事项","申请请假","请假","续假","教务模块","教务只读页面","刷新校园会话") -> "write"
        campusTasks.any { it.title == q } -> "write"
        has("我要请假","明天请假","今天请假","后天请假","想请假","申请请假","请假申请","请假一天","请假两天","请假三天","续假","请个假","约班车","约车","约球","约羽毛球","候补","撤回请假","撤销请假","请假草稿") &&
            !has("状态","记录","进度","通知","时间表") -> "write"
        Regex("请.{1,4}天假").containsMatchIn(q) -> "write"
        has("销假") && has("进度","状态","完成了吗","记录") && !has("撤销","撤回") -> "leave"
        has("提交", "帮我请假", "续借", "取消", "销假", "付款", "帮我预约", "帮我充值") -> "write"
        tool != null -> campusToolNames[tool] ?: "help"
        has("自检", "连接状态") || q.equals("njfu-mcp",true) || q.contains("skill",ignoreCase=true) && !isStudyAdvice(q) -> "status"
        isStudyAdvice(q) -> "help"
        lookup != null -> "lookup"
        has("学籍信息", "学籍卡片", "我的学籍") -> "profile"
        has("培养方案", "培养计划", "教学执行计划") -> "plan"
        has("证明申请记录", "证明历史", "可信证明") -> "certificates"
        has("读者证", "借书证", "图书馆账户", "图书馆账号") -> "reader"
        has("消费统计", "消费汇总", "一卡通汇总", "本月消费", "这个月花了多少") -> "summary"
        has("请假详情", "请假单详情") -> "leaveDetail"
        has("馆藏详情", "图书详情") -> "bookDetail"
        has("请假通知", "请假消息") -> "leaveNews"
        has("班车", "校车") && has("预约记录", "预约状态", "我的预约", "已预约", "乘车记录") -> "rides"
        has("羽毛球") && has("预约记录", "预约状态", "我的预约", "已预约", "候补状态") -> "bookings"
        has("电费", "余电", "电量", "购电", "缴费") &&
            has("记录", "流水", "账单", "缴了多少", "交了多少", "花了多少") -> "electricity"
        has("帮我缴", "帮我交", "帮我充", "帮我买电", "我要充值", "我要缴", "我要交电费", "给宿舍充") -> "write"
        has("电费", "余电", "电量", "购电") -> "powerWeb"
        has("预约", "充值", "缴费") -> "write"
        has("地图", "怎么走", "导航", "怎么去") -> "map"
        has("空教室", "自习", "空闲教室", "教室有空", "空的教室") -> "rooms"
        has("校园卡", "一卡通", "饭卡", "余额") && !has("账单", "消费", "流水") -> "balance"
        has("消费", "账单", "流水") -> "bills"
        has("成绩", "绩点", "分数", "挂科", "GPA", "gpa") -> "grades"
        has("考试", "考场", "期末安排", "什么时候考", "几号考", "哪天考", "几门要考", "期末考", "待考", "考哪几门") -> "exams"
        has("四六级", "四级", "六级") -> "grades"
        has("选课", "已选课程", "选了哪些课", "选上了什么课", "选了什么课") -> "selection"
        has("公告", "通知", "新闻") -> "notices"
        has("借了", "在借", "还书", "借阅") -> "loans"
        has("找书", "搜书", "馆藏", "《") -> "books"
        has("班车", "校车") -> "bus"
        has("羽毛球", "空场") -> "courts"
        has("请假", "假批") -> "leave"
        has("第几周", "教学周") -> "week"
        has("课", "早八") -> if (has("教务", "实时") || follow && initial.action == "schedule") "schedule" else "local"
        follow -> initial.action
        else -> "help"
    }
    val keyword = when (action) {
        "write" -> q
        "lookup" -> lookup?.let { it.value + q.substring(it.range.last + 1).trimStart(' ', '：', ':') }.orEmpty()
        "map" -> Regex("""图书馆|体育馆|食堂|[东南西北]门|校医院|教?[一二三四五六七八九十\d]+号?楼""").find(q)?.value.orEmpty()
        "bookDetail" -> q.replace(Regex("(?i)^.*?(馆藏详情|图书详情|njfu_lib_book_detail)"), "").trim().removeSurrounding("《","》")
        "books" -> q.replace("njfu_lib_search", "", ignoreCase = true).let { q -> q.substringAfter("《", q.replace(Regex("^.*?(找书|搜书|馆藏)"), "")).substringBefore("》").trim() }
        "rooms" -> Regex("""(?:教?[一二三四五六七八九十\d]+号?楼|[0-9][A-Za-z]\d*)""").find(q)?.value
            ?: initial.keyword.takeIf { initial.action == "rooms" }.orEmpty()
        else -> ""
    }
    return CampusQuery(action, date, campus, slot, keyword,
        if (has("一周", "7天")) 7 else if (has("90天", "三个月")) 90 else 30,
        has("四级", "六级", "四六级"), has("学校", "全校", "新闻"))
}

internal fun localDay(schedule: Schedule, today: LocalDate, date: LocalDate, week: Int, sunday: Boolean): String {
    if (schedule.courses.isEmpty()) return "本机还没有课程，请先导入课表，或登录后问「教务课表」。"
    fun monday(d: LocalDate) = d.minusDays((if (sunday) d.dayOfWeek.value % 7 else d.dayOfWeek.value - 1).toLong())
    val target = week + ChronoUnit.WEEKS.between(monday(today), monday(date)).toInt()
    if (target !in 1..53) return "所选日期超出了本机课表的周次范围。"
    val day = date.dayOfWeek.value
    val courses = schedule.courses.filter { (it.day == day || it.day == 0 && day <= 5) &&
        (it.weeks.isEmpty() || target in it.weeks) }.sortedBy { it.startPeriod }
    return "本机课表 · $date · 第 $target 周\n" + courses.joinToString("\n\n") {
        val time = if (it.day == 0) "整周" else "第 " + it.startPeriod + "–" + it.endPeriod + " 节"
        listOf(time, it.name, shortCourseLocation(it.location), it.teacher).filter { s -> s.isNotBlank() }.joinToString("  ")
    }.ifBlank { "本机课表中当天没有课程。" }
}

internal class CampusLogin(val user: String, val password: String)

internal object CampusSession {
    var readEpoch: Long = 0
        private set
    private var active: CampusLogin? = null
    private var verifiedAt = 0L

    fun justVerified(login: CampusLogin?): Boolean = login != null && login === active &&
        android.os.SystemClock.elapsedRealtime() - verifiedAt in 0L..120_000L

    // A service rejection just after interactive authentication must not send the
    // user straight back to the password/SMS form.
    fun queryReply(login: CampusLogin?, answer: String): String {
        if (!answer.startsWith("REAUTH:") || !justVerified(login)) return answer
        val code = Regex("""[ES]1\b""").find(answer)?.value
        return "校园统一认证刚刚通过，当前服务仍未接受登录。请稍后重新查询，或打开官方页面核对。无需重复输入密码。" +
            (code?.let { " 诊断码 $it。" } ?: "")
    }
    private var planner by mutableStateOf(PlannerState())
    private var plannerLoaded = false
    fun modelState(ctx: Context): PlannerState {
        if (plannerLoaded) return planner
        plannerLoaded = true
        val raw = CampusVault.load(ctx, "planner") ?: return planner
        runCatching {
            val json = JsonParser.parseString(raw).asJsonObject
            Planner(json["url"].asString, json["model"].asString, json["key"].asString)
        }.getOrNull()?.let { planner = planner.replace(it) }
        return planner
    }

    fun recordModel(request: PlannerState, result: PlannerHealth): Boolean {
        if (!planner.accepts(request)) return false
        planner = planner.copy(health = result)
        return true
    }

    fun saveModel(ctx: Context, model: Planner?, listed: Boolean = false) {
        plannerLoaded = true
        planner = planner.replace(model, listed)
        CampusVault.save(ctx, "planner", model?.let {
            JsonObject().apply {
                addProperty("url", it.endpoint)
                addProperty("model", it.model)
                addProperty("key", it.key)
            }.toString()
        })
    }
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("campus_session", Context.MODE_PRIVATE)

    fun current(ctx: Context): CampusLogin? {
        val sp = prefs(ctx)
        val owner = Repository.user
        if (sp.getString("owner", owner) != owner) {
            clear(ctx)
            sp.edit().clear().apply()
        }
        if (sp.getBoolean("signed_out", false)) return null
        val user = sp.getString("user", null) ?: owner.takeIf { Repository.hasCredentials() } ?: return null
        active?.takeIf { it.user == user }?.let { return it }
        val password = CampusVault.load(ctx, "login:$user") ?:
            if (owner == user && Repository.hasCredentials()) Repository.pass else ""
        return CampusLogin(user, password)
    }

    fun rememberLogin(ctx: Context, login: CampusLogin) {
        readEpoch++
        CampusAcademicReads.gate.reset()
        if (Repository.user != login.user) {
            val old = Repository.user
            SchoolSession.clear(ctx, old)
            CampusVault.save(ctx, "login:$old", null)
            Repository.pass = ""
            Repository.savedPass = false
            Repository.user = login.user
        }
        active = login
        verifiedAt = android.os.SystemClock.elapsedRealtime()
        CampusVault.save(ctx, "login:" + login.user, login.password)
        prefs(ctx).edit().putString("owner", Repository.user).putString("user", login.user)
            .putBoolean("signed_out", false).apply()
    }

    fun resetSettings(ctx:Context) {
        clear(ctx)
        prefs(ctx).edit().clear().apply()
    }

    fun clear(ctx: Context) {
        readEpoch++
        CampusAcademicReads.gate.reset()
        val user = prefs(ctx).getString("user", null) ?: Repository.user
        CampusVault.save(ctx, "login:$user", null)
        SchoolSession.clear(ctx, user)
        active = null
        verifiedAt = 0L
        prefs(ctx).edit().clear().putBoolean("signed_out", true).apply()
    }
}

internal object CampusRuntime {
    private val authPriority = AcademicAuthPriority()
    private const val READ_STOPPED = "已为本次账号操作停止之前的教务查询，未更新记录。"

    private fun asset(context: Context, name: String) =
        context.assets.open("skills/njfu-mcp/$name").bufferedReader().use { it.readText() }

    // Serialize interpreter startup, queries and logout. Credentials never enter the planner.
    @Synchronized
    private fun execute(context: Context, login: CampusLogin?, request: JsonObject, isolated: Boolean, readTicket: Long?,
                        verified: (String) -> Unit): String {
        // Legacy jars could import an unverified manual browser session. Never adopt them.
        val root = File(context.noBackupFilesDir, "campus-mcp-v2")
        if (request["action"].asString == "logout") {
            if (Python.isStarted()) Python.getInstance().getModule("campus_tasks").callAttr("invalidate")
            val owner = login?.user?.takeIf { it.isNotBlank() } ?: return "已退出助手。"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8))
            val name = digest.joinToString("") { "%02x".format(it) }
            val cleared = listOf(root, File(context.noBackupFilesDir, "campus-mcp")).map { base ->
                val account = File(base, name)
                !account.exists() || account.deleteRecursively()
            }.all { it }
            return if (cleared) "已清除助手登录状态。" else "未能清除全部会话，请稍后重试。"
        }
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        // Check again after interpreter startup. Authentication might have overtaken this old read.
        if (readTicket != null && !authPriority.accepts(readTicket)) return READ_STOPPED
        val module = Python.getInstance().getModule("campus_agent")
        val action = request["action"].asString
        val result = module.callAttr(
            "run", root.absolutePath, login?.user.orEmpty(),
            if (action == "login" || action == "verify") login?.password.orEmpty() else "",
            asset(context, "SKILL.md"), asset(context, "references/tools.md"), request.toString()
        ).toString()
        if (isolated && login != null && action in setOf("login","verify") && result == "ok") {
            // Optional propagation must not turn a successful school login into a retry.
            verified(runCatching { module.callAttr("school_session",root.absolutePath,login.user).toString() }.getOrDefault(""))
        }
        return result
    }

    suspend fun run(context: Context, login: CampusLogin?, request: JsonObject):String {
        val action = request["action"].asString
        val account = if (action == "logout") CampusLogin(Repository.user, "") else login
        val isolated = login != null && action in setOf("login","verify") && SchoolSession.isolated()
        val schoolRead = action == "academic" || CampusAcademicReads.isSchoolRead(action)
        val readTicket = if (schoolRead) authPriority.ticket() ?: return READ_STOPPED else null
        var ticket: String? = null
        val result = withContext(Dispatchers.IO) {
            val exec = { execute(context, account, request, isolated, readTicket) { ticket = it } }
            try {
                if (action in setOf("login","verify","logout")) {
                    // This signal must run outside execute's lock. Pending reads wake immediately;
                    // an HTTP exchange already on the wire completes before account state changes.
                    authPriority.withAuth(
                        pause = {
                            if (Python.isStarted()) {
                                Python.getInstance().getModule("njfu_mcp.jwxt_pacing").callAttr("pause_for_auth")
                                true
                            } else false
                        },
                        resume = { Python.getInstance().getModule("njfu_mcp.jwxt_pacing").callAttr("resume_after_auth"); Unit },
                        action = exec
                    )
                } else exec()
            }
            catch (_: Exception) { "无法启动南林助手，请检查设备存储空间或重启应用。" }
            catch (_: LinkageError) { "设备无法加载校园服务组件。" }
        }
        ticket?.let { fresh ->
            if (login != null) withContext(Dispatchers.Main.immediate) {
                // Discard any service logins entered manually under an unknown identity.
                SchoolSession.clear(context, login.user)
                if (fresh.isNotEmpty()) runCatching {
                    SchoolSession.manager(context, login.user)?.let { SchoolSession.publish(it, fresh) }
                }
            }
        }
        return if (readTicket != null && !authPriority.accepts(readTicket)) READ_STOPPED else result
    }

    // Optional OpenAI-compatible planner. Only the question and public action descriptions are sent.
    // The remote model cannot choose arbitrary MCP names, supply credentials or see tool results.
    suspend fun plan(config: Planner, question: String, base: CampusQuery, gateway: ModelGateway = ModelGateway(),
                     direct: Boolean = false): CampusQuery =
        withContext(Dispatchers.IO) {
            if (direct) return@withContext base.copy(action="reply",reply=gateway.chat(config,question))
            val prompt = """你是南林助手。今天是 ${base.date}。一般问答直接回复中文纯文本，不要编造校园数据。询问助手能做什么时返回 help。手机端提供的功能如下：$campusHelp
                |查询个人校园信息时用 route_campus_query 工具，无工具则只返回 JSON 如 {"action":"exams"}。
                |仅支持 ${plannerActions.joinToString()}。考试安排 exams，选课结果 selection，成绩 grades，
                |课表 schedule，空教室 rooms，图书检索 books，借阅 loans，一卡通余额 balance，电费 powerWeb。
                |写操作返回 write，无法支持的校园服务返回 help。可选 date 为 YYYY-MM-DD，campus 为 xz、bm、ha，slot 为
                |0102、0304、0506、0708、091011，keyword 只填用户原文中的书名或教学楼。""".trimMargin()
            val plan = gateway.plan(config, question, prompt)
            if (plan["action"].asString == "reply") return@withContext base.copy(action="reply",reply=plan["text"].asString)
            fun field(name: String) = plan[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            base.copy(action = plan["action"].asString,
                date = field("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: base.date,
                campus = field("campus")?.takeIf { it in campuses } ?: base.campus,
                slot = field("slot")?.takeIf { it in campusSlots } ?: base.slot,
                keyword = field("keyword")?.takeIf { it.length <= 50 && question.contains(it) }.orEmpty())
        }
}
