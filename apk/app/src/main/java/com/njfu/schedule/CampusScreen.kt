package com.njfu.schedule

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.launch
import java.time.LocalDate

internal typealias CampusCall = suspend (Context, CampusLogin?, com.google.gson.JsonObject) -> String

private enum class Panel(val title: String) {
    Tasks("校园办理"), Result("查询结果"), Chat("南林助手"), Power("电费缴费记录"), Rooms("找空教室"), Map("校园地图"), Account("账号"), Model("模型"),
    Icard("南林智慧校园"), PowerWeb("查电费")
}

internal fun visit(ctx: Context, url: String) {
    try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    catch (_: Exception) { Toast.makeText(ctx, "没有可用的浏览器", Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun CampusScreen(th: AppColors, schedule: Schedule, today: LocalDate, week: Int,
    start: String = "chat", onOverview: (String, String) -> Unit = { _, _ -> },
    onSessionChanged: () -> Unit = {}, modelGateway: ModelGateway = ModelGateway(),
    campusCall: CampusCall = CampusRuntime::run, readGate: AcademicReadGate = CampusAcademicReads.gate, close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val power = LocalPower.current
    val roomPrefs = remember { ctx.getSharedPreferences("room_filters", Context.MODE_PRIVATE) }
    val campus = schedule.campus.takeIf { it in campuses } ?: "xz"
    val base = CampusQuery("local", today, campus, defaultSlot(campus))
    fun roomDefaults() = base.copy(
        campus = roomPrefs.getString("campus", campus)?.takeIf { it in campuses } ?: campus,
        slot = roomPrefs.getString("slot", null)?.takeIf { it in campusSlots } ?: base.slot,
        keyword = roomPrefs.getString("keyword", "").orEmpty()
    )
    val first = if (start == "chat") Panel.Chat else Panel.Result
    var panel by remember { mutableStateOf(first) }
    var back by remember { mutableStateOf(first) }
    var chosenTask by remember { mutableStateOf<CampusTask?>(null) }
    var busy by remember { mutableStateOf(false) }
    var schoolBusy by remember { mutableStateOf(false) }
    val visibleInputs by rememberUpdatedState(Triple(start,today,schedule.term))
    var login by remember { mutableStateOf(CampusSession.current(ctx)) }
    val plannerState = CampusSession.modelState(ctx)
    var direct by remember(plannerState.revision) { mutableStateOf(false) }
    var pending by remember { mutableStateOf<CampusQuery?>(null) }
    var previous by remember { mutableStateOf<CampusQuery?>(null) }
    var form by remember { mutableStateOf(base) }
    var result by remember { mutableStateOf("") }
    var accountNote by remember { mutableStateOf("") }
    var sms by remember { mutableStateOf<CampusLogin?>(null) }
    val messages = remember { mutableStateListOf<Pair<Boolean, String>>() }
    val scroll = rememberScrollState()
    val keyboard = LocalSoftwareKeyboardController.current

    fun go(next: Panel) {
        if (next == Panel.Account) {
            back = panel
            accountNote = ""
            sms = null
        }
        panel = next
    }
    fun exit() {
        if (panel == Panel.Power && start in listOf("powerWeb", "electricity")) go(Panel.PowerWeb)
        else if (panel == Panel.Result || panel == Panel.Chat || panel == Panel.Account && start == "account" ||
            start in listOf("rooms", "map", "electricity", "icard", "powerWeb", "model") && panel != Panel.Account) close()
        else if (panel == Panel.Account) {
            pending = null
            sms = null
            go(back)
        } else go(Panel.Chat)
    }
    fun respond(text: String) {
        if (panel == Panel.Chat) messages.add(false to text) else result = text
    }
    fun executePlan(plan: CampusQuery) {
        busy = true
        schoolBusy = CampusAcademicReads.isSchoolRead(plan.action)
        val origin = panel
        val inputs = visibleInputs
        val account = login
        val epoch = CampusSession.readEpoch
        scope.launch {
            try {
                val received = CampusAcademicReads.tool(ctx,account,today,plan,schedule.term,campusCall,readGate)
                val answer = CampusSession.queryReply(account,received.value?.raw.orEmpty())
                if (account != null && (CampusSession.readEpoch != epoch || CampusSession.current(ctx)?.user != account.user)) return@launch
                if (panel != origin || visibleInputs != inputs) return@launch
                when {
                    answer.startsWith("REAUTH:") -> {
                        // An expired school session is not a logout. Keep the account and dorm binding.
                        result = ""
                        pending = plan
                        go(Panel.Account)
                        accountNote = answer.substringAfter(':')
                    }
                    plan.action == "overview" && answer.startsWith("{") -> {
                        account?.let { onOverview(it.user, answer) }
                        if (received.notice.isNotBlank()) Toast.makeText(ctx, received.notice, Toast.LENGTH_SHORT).show()
                        close()
                    }
                    else -> {
                        val source = if (panel == Panel.Chat && plan.action in campusToolNames.values)
                            "njfu-mcp · " + (gradeTabs[plan.action] ?: serviceTitles[plan.action] ?: "校园查询") + "\n" else ""
                        respond(source + listOf(received.notice,answer).filter { it.isNotBlank() }.joinToString("\n"))
                    }
                }
            } finally { busy = false; schoolBusy = false }
        }
    }
    fun query(plan: CampusQuery) {
        if (plan.action == "reply") {
            respond("模型回复\n" + plan.reply)
            previous = null
            return
        }
        previous = plan
        when (plan.action) {
            "map" -> { form = plan; go(Panel.Map) }
            "capabilities", "help" -> {
                previous = null
                respond(campusHelp)
            }
            "account" -> go(Panel.Account)
            "write" -> {
                previous = null
                if (plan.keyword.contains("电费") || plan.keyword.contains("充值")) {
                    respond("请在查电费或一卡通官方页面自行确认支付。")
                } else {
                    chosenTask = taskFor(plan.keyword)
                    form = plan
                    go(Panel.Tasks)
                }
            }
            "local" -> respond(localDay(schedule, today, plan.date, week, Repository.weekStartSunday))
            "rooms" -> if (plan.slot !in campusSlots) respond("教务可查第 1–11 节，请重新选择。") else {
                form = plan
                result = ""
                go(Panel.Rooms)
            }
            "electricity" -> { form = plan; result = ""; go(Panel.Power) }
            "powerWeb" -> { form = plan; result = ""; go(Panel.PowerWeb) }
            else -> {
                if (plan.action != "status" && login == null) {
                    pending = plan
                    go(Panel.Account)
                    accountNote = "登录后将通过 njfu-mcp 继续查询" + (gradeTabs[plan.action] ?: serviceTitles[plan.action]).orEmpty() + "。"
                    return
                }
                executePlan(plan)
            }
        }
    }
    fun send(text: String, useChat: Boolean = false) {
        if (busy || text.isBlank()) return
        keyboard?.hide()
        val question = text.trim()
        if (Regex("密码|验证码|令牌|[0-9]{6,}|sk-|Bearer |password|token|api[_ ]?key|cookie", RegexOption.IGNORE_CASE).containsMatchIn(question)) {
            respond("请勿在对话中发送个人凭据。登录请点右上角「账号」。")
            return
        }
        val local = planCampusQuery(question, base, today, previous)
        if (local.action !in setOf("write","account")) messages.add(true to question)
        val request = CampusSession.modelState(ctx)
        val model = request.config
        // Campus lookups always use the on-device tools. A model cannot read the
        // account by itself and should never receive the user's academic records.
        if (model == null || local.action != "help" || question.contains("njfu_", ignoreCase = true)) query(local)
        else if (request.health == PlannerHealth.Recheck) {
            respond("上次模型认证失败。本次未发送给模型。点右上角「需检查密钥」核对服务商与 Key，可读取模型列表重新检查。")
            if (!useChat) query(local)
        }
        else {
            busy = true
            scope.launch {
                val account = CampusSession.current(ctx)?.user
                fun current() = CampusSession.modelState(ctx).accepts(request) && CampusSession.current(ctx)?.user == account
                val plan = try {
                    val plainChat = useChat && (isStudyAdvice(question) ||
                        !Regex("njfu|查|学校|校园|教务|我的|本周|这周|今天|明天|下周", RegexOption.IGNORE_CASE).containsMatchIn(question))
                    val result = CampusRuntime.plan(model, question, base, modelGateway, plainChat)
                    if (!current()) return@launch
                    CampusSession.recordModel(request, PlannerHealth.Working)
                    result
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: ModelIssue) {
                    if (!current()) return@launch
                    CampusSession.recordModel(request, if (e.httpStatus == 401) PlannerHealth.Recheck else PlannerHealth.Configured)
                    respond("模型未完成查询：" + e.hint + if (useChat) "" else " 已改用本地识别。")
                    if (useChat) return@launch
                    local
                } catch (_: Exception) {
                    if (!current()) return@launch
                    CampusSession.recordModel(request, PlannerHealth.Configured)
                    respond("模型连接或配置异常。请到模型设置测试对话。")
                    if (useChat) return@launch
                    local
                } finally { busy = false }
                if (plan.action == "write") {
                    respond("请点「校园办理」选择事项。助手不会根据模型回复提交申请。")
                } else query(plan)
            }
        }
    }
    fun lookup(plan: CampusQuery) {
        if (busy) return
        keyboard?.hide()
        result = ""
        previous = plan
        if (plan.action == "rooms") roomPrefs.edit().putString("campus", plan.campus)
            .putString("slot", plan.slot).putString("keyword", plan.keyword).apply()
        if (login == null) {
            pending = plan
            go(Panel.Account)
        } else executePlan(plan)
    }
    fun authenticate(credentials: CampusLogin?, code: String) {
        keyboard?.hide()
        busy = true
        accountNote = ""
        scope.launch {
            val action = if (credentials == null) "logout" else if (code.isBlank()) "login" else "verify"
            val request = base.copy(action = action).json(today).apply { if (code.isNotBlank()) addProperty("code", code) }
            val outcome = try { campusCall(ctx, credentials, request) } finally { busy = false }
            when {
                credentials == null -> {
                    power.logout()
                    CampusSession.clear(ctx)
                    login?.let { onOverview(it.user, "") }
                    login = null
                    sms = null
                    pending = null
                    previous = null
                    messages.clear()
                    result = ""
                    onSessionChanged()
                    accountNote = outcome
                }
                outcome == "sms" -> { sms = credentials; accountNote = "短信已发送，请输入验证码。" }
                outcome == "ok" -> {
                    CampusSession.rememberLogin(ctx, credentials)
                    login = credentials
                    onSessionChanged()
                    sms = null
                    go(back)
                    val plan = pending
                    pending = null
                    if (plan != null) {
                        if (back == Panel.Chat || back == Panel.Result) query(plan) else lookup(plan)
                    } else if (start == "account") close() else respond("已连接南林统一身份认证。")
                }
                else -> accountNote = outcome
            }
        }
    }

    LaunchedEffect(start) {
        when (start) {
            "chat" -> Unit
            "account" -> go(Panel.Account)
            "model" -> go(Panel.Model)
            "icard" -> go(Panel.Icard)
            "powerWeb", "electricity" -> go(Panel.PowerWeb)
            "rooms" -> { form = roomDefaults(); go(Panel.Rooms) }
            "level" -> query(base.copy(action = "grades", level = true))
            else -> query(base.copy(action = start, school = start == "notices"))
        }
    }
    val inline = start == "chat"
    androidx.activity.compose.BackHandler(enabled = inline && panel != Panel.Chat) { exit() }
    val content: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize().background(th.bg)
            .then(if (inline) Modifier else Modifier.safeDrawingPadding().imePadding())) {
            Row(Modifier.fillMaxWidth().background(th.surface).padding(vertical = 6.dp, horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (panel != Panel.Chat) IconButton(onClick = { if (busy) close() else exit() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                }
                Text(if (panel == Panel.Result) serviceTitles[start] ?: panel.title else panel.title, fontWeight = FontWeight.Bold, fontSize = 19.sp, modifier = Modifier.weight(1f))
                if (panel == Panel.Chat) {
                    TextButton(enabled = !busy, onClick = { go(Panel.Model) }) {
                        Text(if (plannerState.config == null) "本地模式" else plannerState.health.label)
                    }
                }
                if (panel !in listOf(Panel.Account, Panel.Model, Panel.Map, Panel.Icard, Panel.PowerWeb, Panel.Tasks)) {
                    TextButton(enabled = !busy, onClick = { go(Panel.Account) }) {
                        Text(if (login == null) "账号" else "校园账号")
                    }
                }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (schoolBusy) Text(SCHOOL_READ_PROGRESS, Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),
                    color=th.textSecondary,fontSize=12.sp)
            }
            if (panel == Panel.Chat) {
                var menu by remember { mutableStateOf(false) }
                LaunchedEffect(messages.size, panel, scroll.maxValue) {
                    if (messages.isNotEmpty()) scroll.scrollTo(scroll.maxValue)
                }
                Column(Modifier.weight(1f).verticalScroll(scroll).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        listOf(Panel.PowerWeb, Panel.Rooms, Panel.Map).forEachIndexed { i, destination ->
                            val color = th.cardColors[i % th.cardColors.size]
                            Column(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(18.dp)).background(color.first)
                                .clickable(enabled = !busy) {
                                    form = if (destination == Panel.Rooms) roomDefaults() else base
                                    result = ""
                                    go(destination)
                                }.padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                SheetIcon(listOf(SheetGlyph.Account, SheetGlyph.School, SheetGlyph.Place)[i], color.second, 26.dp)
                                Spacer(Modifier.height(8.dp))
                                Text(destination.title, fontSize = 14.sp, lineHeight=19.sp,
                                    textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                                    color = color.second, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_campus), null, tint = th.accent)
                        Spacer(Modifier.width(8.dp))
                        Text("第 $week 周 · " + campuses[campus], color = th.textSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text("校园办理", color = th.accent, modifier = Modifier.clickable(enabled=!busy) { send("校园办理") }.padding(horizontal = 8.dp))
                        Text("全部功能", color = th.accent, modifier = Modifier.clickable { menu = true }.padding(horizontal = 8.dp))
                    }
                    Surface(shape = RoundedCornerShape(18.dp), color = th.surface) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("今天想查什么？", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text(if (login == null) "课表可离线查。登录校园账号后可查更多服务。" else "课表可离线查，校园查询共用当前账号。", color = th.textSecondary,
                                fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp))
                            listOf("明天有什么课", "查一卡通余额", "最近的考试安排", "学校通知", "本地服务自检").forEach {
                                Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { send(it) }.padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(it, Modifier.weight(1f), fontSize = 15.sp)
                                    SheetIcon(SheetGlyph.Arrow, th.textSecondary, 16.dp)
                                }
                            }
                        }
                    }
                    messages.forEach { (mine, text) ->
                        Surface(Modifier.align(if (mine) Alignment.End else Alignment.Start),
                            shape = RoundedCornerShape(16.dp), color = if (mine) th.accent else th.surface) {
                            SelectionContainer { Text(text, Modifier.padding(14.dp), fontSize = 15.sp,
                                color = if (mine) th.onAccent else th.textPrimary) }
                        }
                    }
                }
                if (menu) AlertDialog(onDismissRequest = { menu = false },
                    title = { Text("全部功能") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            OutlinedButton({menu=false; send("校园办理")},Modifier.fillMaxWidth(),enabled=!busy) {
                                Text("校园办理 · 请假、续借与预约")
                            }
                            campusExamples.forEach { (group, examples) ->
                                Text(group, color = th.accent, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
                                examples.chunked(2).forEach { pair ->
                                    Row(Modifier.fillMaxWidth()) {
                                        pair.forEach { example ->
                                            TextButton({ menu = false; send(example) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                                Text(example)
                                            }
                                        }
                                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }, confirmButton = { TextButton({ menu = false }) { Text("关闭") } })
                var question by remember { mutableStateOf("") }
                if (plannerState.config != null) {
                    Row(Modifier.fillMaxWidth().background(th.surface).padding(horizontal = 12.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        FilterChip(selected=direct, enabled=!busy, onClick={ direct = !direct },
                            label={ Text("直接问模型") })
                        Spacer(Modifier.width(8.dp))
                        Text(if (direct) "校园查询仍走 njfu-mcp，问答可能计费" else "校园查询由本机 njfu-mcp 处理",
                            fontSize=12.sp, color=th.textSecondary)
                    }
                }
                fun submit() { send(question, direct); question = "" }
                Row(Modifier.fillMaxWidth().background(th.surface).padding(12.dp).testTag("campusComposer"), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(value = question, onValueChange = { question = it.take(300) },
                        modifier = Modifier.weight(1f).testTag("campusQuestion"), shape = RoundedCornerShape(24.dp),
                        placeholder = { Text("查成绩、考试或提问",maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, enabled = !busy, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submit() }))
                    IconButton(onClick = { submit() }, enabled = !busy && question.isNotBlank()) {
                        Icon(Icons.AutoMirrored.Filled.Send, "发送")
                    }
                }
            } else if (panel == Panel.Tasks) {
                TaskPanel(chosenTask, form.date, login, campusCall, { go(Panel.Account) }, { go(Panel.Chat) })
            } else if (panel == Panel.Map) {
                CampusMap(th, form.campus, schedule, form.keyword)
            } else if (panel == Panel.PowerWeb || panel == Panel.Icard) {
                IcardPage(panel == Panel.PowerWeb, th, onBills = if (panel == Panel.PowerWeb) ({
                    form = base; result = ""; go(Panel.Power)
                }) else null, onAccount = { go(Panel.Account) })
            } else key(panel) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(13.dp)) {
                    when (panel) {
                        Panel.Result -> {
                            if (busy && !schoolBusy) Text("正在查询…",color=th.textSecondary)
                            if (result.isNotBlank()) SelectionContainer { Text(result, color=th.textPrimary) }
                            if (!busy) TextButton({ query(base.copy(action=start,school=start=="notices")) }) { Text("重新查询") }
                        }
                        Panel.Rooms -> {
                            Text("校区", fontWeight = FontWeight.Bold)
                            ChoiceRow(campuses, form.campus, !busy) { form = form.copy(campus = it); result = "" }
                            Text("上课日期", fontWeight = FontWeight.Bold)
                            val day = form.date
                            OutlinedButton(enabled = !busy, onClick = {
                                DatePickerDialog(ctx, { _, y, m, d ->
                                    form = form.copy(date = LocalDate.of(y, m + 1, d))
                                    result = ""
                                }, day.year, day.monthValue - 1, day.dayOfMonth).show()
                            }) { Text("$day   " + dayName(day.dayOfWeek.value)) }
                            Text("节次", fontWeight = FontWeight.Bold)
                            ChoiceRow(campusSlots, form.slot, !busy) { form = form.copy(slot = it); result = "" }
                            CampusField("教学楼或教室号（可选）", form.keyword, !busy) {
                                form = form.copy(keyword = it.take(50)); result = ""
                            }
                            Text("按教务周历和排课记录查询，不含临时占用。", color = th.textSecondary)
                            Button({ lookup(form.copy(action = "rooms")) }, Modifier.fillMaxWidth(), enabled = !busy) { Text("查询空教室") }
                        }
                        Panel.Power -> {
                            OutlinedButton({ go(Panel.PowerWeb) }, Modifier.fillMaxWidth()) { Text("查看宿舍余电") }
                            Text("一卡通电费记录", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text("按商户和摘要筛选购电相关交易，不能据此推算宿舍余电。", color = th.textSecondary)
                            ChoiceRow(mapOf(7 to "近 7 天", 30 to "近 30 天", 90 to "近 90 天"), form.days, !busy) {
                                form = form.copy(days = it); result = ""
                            }
                            Button({ lookup(form.copy(action = "electricity")) }, Modifier.fillMaxWidth(), enabled = !busy) { Text("查询缴费记录") }
                        }
                        Panel.Account -> AccountPanel(busy, login, sms, accountNote, ::authenticate) { sms = null; accountNote = "" }
                        Panel.Model -> key(plannerState.revision) {
                            ModelPanel(plannerState, modelGateway) { config, listed, tested ->
                                CampusSession.saveModel(ctx, config, listed)
                                if (tested) CampusSession.recordModel(CampusSession.modelState(ctx), PlannerHealth.Working)
                                if (start == "model") close() else go(Panel.Chat)
                            }
                        }
                        else -> Unit
                    }
                    if (panel in listOf(Panel.Rooms, Panel.Power) && result.isNotBlank()) {
                        Surface(shape = RoundedCornerShape(16.dp), color = th.surface) {
                            SelectionContainer { Text(result, Modifier.fillMaxWidth().padding(16.dp)) }
                        }
                    }
                }
            }
        }
    }
    if (inline) {
        SecureCampusWindow(login != null || panel == Panel.Tasks || panel == Panel.Account || panel == Panel.Model || panel == Panel.PowerWeb || panel == Panel.Icard)
        content()
    } else Dialog(onDismissRequest = { if (busy) close() else exit() },
        properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false,
            securePolicy=SecureFlagPolicy.SecureOn)) {
        // Older Compose dialogs request the full display but Android can crop their
        // floating window to the system bars. Let safeDrawingPadding own the insets.
        val window = (LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        DisposableEffect(window) {
            if (android.os.Build.VERSION.SDK_INT >= 30 && window != null) {
                window.attributes = window.attributes.apply {
                    setFitInsetsTypes(0)
                    layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            onDispose { }
        }
        content()
    }
}

private val serviceTitles = mapOf("bookDetail" to "馆藏详情", "leaveDetail" to "请假详情", "lookup" to "全校课表", "profile" to "学籍信息", "plan" to "培养方案",
    "certificates" to "证明申请记录", "summary" to "本月消费统计", "reader" to "读者证状态",
    "rides" to "班车预约记录", "bookings" to "羽毛球预约状态", "leaveNews" to "请假通知", "overview" to "教务概览", "notices" to "校园通知", "balance" to "饭卡余额",
    "bills" to "消费账单", "loans" to "在借图书", "courts" to "羽球空场", "bus" to "校车班次",
    "leave" to "请假进度", "week" to "教学周", "status" to "校园服务自检")

@Composable
internal fun SecureCampusWindow(enabled:Boolean) {
    val window = (LocalContext.current as? android.app.Activity)?.window
    DisposableEffect(window,enabled) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val add = enabled && window != null && (window.attributes.flags and flag) == 0
        if (add) window?.addFlags(flag)
        onDispose { if (add) window?.clearFlags(flag) }
    }
}

@Composable
internal fun <T> ChoiceRow(items: Map<T, String>, selected: T, enabled: Boolean = true, select: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEach { (key, title) ->
            FilterChip(selected = key == selected, onClick = { select(key) }, label = { Text(title) }, enabled = enabled)
        }
    }
}

@Composable
internal fun CampusField(title: String, value: String, enabled: Boolean = true, secret: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(title) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) androidx.compose.ui.text.input.KeyboardType.Password
            else androidx.compose.ui.text.input.KeyboardType.Text),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun AccountPanel(busy: Boolean, login: CampusLogin?, sms: CampusLogin?, note: String,
    auth: (CampusLogin?, String) -> Unit, cancelSms: () -> Unit) {
    var user by remember { mutableStateOf(Repository.user) }
    var pass by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    Text("南林统一身份认证", fontSize = 19.sp, fontWeight = FontWeight.Bold)
    Text("请在这里完成校园统一认证，供 njfu-mcp 查询教务。只在网页中登录不会同步到助手。")
    if (note.isNotBlank()) Text(note, fontWeight = FontWeight.Bold)
    if (sms != null) {
        CampusField("短信验证码", code, !busy, true) { code = it.filter(Char::isDigit).take(6) }
        Button({ auth(sms, code); code = "" }, enabled = !busy && code.length == 6) { Text("验证并登录") }
        TextButton(cancelSms, enabled = !busy) { Text("重新登录") }
    } else {
        var manual by remember(login) { mutableStateOf(login == null || login.password.isBlank()) }
        if (login != null) Text("账号尾号 " + login.user.takeLast(3) +
            if (CampusSession.justVerified(login)) " · 刚刚通过统一认证" else " · 已保存账号，具体服务以查询结果为准")
        val saved = login?.takeIf { it.password.isNotBlank() } ?:
            if (Repository.savedPass && Repository.user.isNotBlank() && Repository.pass.isNotEmpty())
                CampusLogin(Repository.user, Repository.pass) else null
        if (saved != null) {
            Button({ auth(saved, "") }, enabled = !busy) {
                Text(if (login == null) "用课表已保存的账号登录" else "用已保存的账号重新登录")
            }
        }
        if (!manual) TextButton({ manual = true }, enabled = !busy) { Text("重新输入密码") }
        else {
            CampusField("学号 / 工号", user, !busy && login == null) { user = it.trim().take(40) }
            CampusField("统一身份认证密码", pass, !busy, true) { pass = it.take(128) }
            Button({ auth(CampusLogin(user, pass), ""); pass = "" }, enabled = !busy && user.isNotBlank() && pass.isNotBlank()) {
                Text("登录并继续")
            }
        }
    }
    if (login != null) TextButton({ auth(null, "") }, enabled = !busy) { Text("退出校园账号并清除宿舍信息") }
}

@Composable
private fun ApiField(title: String, value: String, secret: Boolean = false, update: (String) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var reveal by remember { mutableStateOf(false) }
    val masked = secret && !reveal
    Column {
        OutlinedTextField(value, update, Modifier.fillMaxWidth().testTag("api-$title"),
            singleLine = true, label = { Text(title) },
            keyboardOptions = KeyboardOptions(keyboardType = if (masked)
                androidx.compose.ui.text.input.KeyboardType.Password else androidx.compose.ui.text.input.KeyboardType.Uri),
            visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (secret) TextButton(onClick = { reveal = !reveal }) { Text(if (masked) "显示" else "隐藏") }
            TextButton(onClick = { update("") }, enabled = value.isNotEmpty()) { Text("清空") }
            TextButton(onClick = {
                val text = clipboard.getText()?.text.orEmpty().trim()
                if (text.isNotBlank()) update(text)
                else Toast.makeText(context, "剪贴板里没有文本", Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.testTag("paste-$title")) { Text("粘贴") }
            if (!masked) TextButton(enabled = value.isNotBlank(), onClick = {
                val data = android.content.ClipData.newPlainText(title, value)
                if (secret && android.os.Build.VERSION.SDK_INT >= 33) {
                    data.description.extras = android.os.PersistableBundle().apply {
                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(data)
            }) { Text("复制") }
        }
    }
}

@Composable
internal fun ModelPanel(state: PlannerState, gateway: ModelGateway = ModelGateway(), save: (Planner?, Boolean, Boolean) -> Unit) {
    val current = state.config
    var url by remember { mutableStateOf(current?.endpoint.orEmpty()) }
    var name by remember { mutableStateOf(current?.model.orEmpty()) }
    var key by remember { mutableStateOf(current?.key.orEmpty()) }
    var ids by remember(url,key) { mutableStateOf(emptyList<String>()) }
    var note by remember(url,key) { mutableStateOf("") }
    var expanded by remember(url,key) { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testNote by remember(url,key,name) { mutableStateOf("") }
    var passed by remember(url,key,name) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun origin(value: String) = runCatching { ModelUrls.from(value).chat.rawAuthority.lowercase() }.getOrNull()
    fun updateEndpoint(value: String) {
        if (key.isNotBlank() && origin(url) != origin(value)) key = ""
        url = value
    }
    val urls = runCatching { ModelUrls.from(url) }.getOrNull()
    Text("本地模式", fontWeight = FontWeight.Bold)
    Text("常用问法直接在手机识别。校园查询由本机 njfu-mcp 和配套 Skill 处理。")
    OutlinedButton(onClick = { save(null,false,false) }) { Text("使用本地模式") }
    HorizontalDivider()
    Text("可选模型辅助", fontWeight = FontWeight.Bold)
    if (state.health == PlannerHealth.Recheck) Text("上次认证失败，模型请求已暂停。请核对服务商与完整 API Key，再读取模型列表。")
    Text("成绩、考试等已识别的查询由本机 njfu-mcp 处理。未识别的问句会发给指定模型，可能产生费用。不附带聊天记录、学校凭据或查询结果。配置在本机加密保存，切回本地模式即可删除。")
    OutlinedButton(onClick = {
        updateEndpoint(DEEPSEEK_BASE)
        name = DEEPSEEK_DEFAULT
    }, enabled = !loading && !testing) { Text("使用 DeepSeek 官方配置") }
    ApiField("API 地址", url, update = ::updateEndpoint)
    Text("可填服务根地址、/v1 或完整 /chat/completions。更换服务商需重新填写 Key。", fontSize = 13.sp)
    ApiField("模型名称", name) { name = it }
    ApiField("API Key", key, secret = true) { key = it }
    if (url.isNotBlank() && urls == null) Text(runCatching { ModelUrls.from(url); "" }.exceptionOrNull()?.message ?: "无效的 API 地址")
    urls?.let { Text("密钥仅发送到 " + it.chat.rawAuthority + "。读取模型列表不发送对话，不发起生成。",fontSize=13.sp) }
    OutlinedButton(enabled = urls != null && key.isNotBlank() && !loading && !testing, onClick = {
        val originalUrl = url
        val originalKey = key
        loading = true
        scope.launch {
            try {
                val found = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    gateway.models(originalUrl, originalKey.trim())
                }
                if (url == originalUrl && key == originalKey) {
                    ids = found
                    if (state.matchesListEndpoint(originalUrl, cleanApiKey(originalKey)) && state.health != PlannerHealth.Working)
                        CampusSession.recordModel(state, PlannerHealth.Listed)
                    note = "列表读取成功，找到 " + found.size + " 个模型。聊天权限以实际发送结果为准。"
                    expanded = true
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: ModelIssue) {
                if (url == originalUrl && key == originalKey) {
                    ids = emptyList()
                    note = e.hint
                    // Some compatible providers authorize chat and model listing separately.
                    // Only a rejected chat request pauses automatic planning.
                }
            }
            catch (_: Exception) { if (url == originalUrl && key == originalKey) note = "无法读取模型列表。请检查网络，或手动填写模型 ID。" }
            finally { loading = false }
        }
    }) { Text(if (loading) "正在读取模型列表…" else "读取可用模型（检查连接）") }
    if (note.isNotBlank()) Text(note,fontSize=13.sp)
    if (ids.isNotEmpty()) Box {
        TextButton({ expanded = true }) { Text("选择已发现的模型") }
        DropdownMenu(expanded, { expanded = false }, modifier=Modifier.heightIn(max=280.dp)) {
            ids.take(200).forEach { id -> DropdownMenuItem(text={Text(id)},onClick={name=id;expanded=false},
                modifier=Modifier.testTag("model-choice-" + id)) }
        }
    }
    val ready = urls != null && name.isNotBlank() && cleanApiKey(key).isNotBlank() && !loading && !testing
    OutlinedButton(enabled=ready, onClick={
        val draft = Planner(url,name.trim(),key)
        fun unchanged() = draft.endpoint == url && draft.model == name.trim() && draft.key == cleanApiKey(key)
        fun record(health: PlannerHealth) {
            if (draft.model == current?.model && state.matchesListEndpoint(draft.endpoint,draft.key))
                CampusSession.recordModel(state,health)
        }
        testing = true
        passed = false
        testNote = ""
        scope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    gateway.chat(draft,"请只回复 OK。")
                }
                if (unchanged()) {
                    passed = true
                    testNote = "对话测试成功，已收到模型正文。"
                    record(PlannerHealth.Working)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: ModelIssue) {
                if (unchanged()) {
                    testNote = e.hint
                    record(if (e.httpStatus == 401) PlannerHealth.Recheck else PlannerHealth.Configured)
                }
            } catch (_: Exception) {
                if (unchanged()) testNote = "对话测试失败，请检查接口地址和网络。"
            } finally { testing = false }
        }
    }) { Text(if (testing) "正在测试对话…" else "测试对话（发送一次，可能计费）") }
    if (testNote.isNotEmpty()) Text(testNote)
    Button({ urls?.let {
        val config = Planner(it.chat.toString(), name.trim(), key)
        save(config, ids.isNotEmpty(), passed)
    } }, enabled = ready) {
        Text("同意并启用模型辅助")
    }
}
