package com.njfu.schedule

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime

internal enum class CampusSection(val title: String, val glyph: ImageVector) {
    Home("首页", Icons.Default.Home), Timetable("课表", Icons.Default.DateRange),
    Grades("成绩", Icons.Default.School), Assistant("助手", Icons.Default.ChatBubble), Tools("工具", Icons.Default.Widgets), Me("我的", Icons.Default.Person)
}

@Composable
internal fun CampusNavigation(th: AppColors, selected: CampusSection, onSelect: (CampusSection) -> Unit) {
    Row(Modifier.fillMaxWidth().background(th.surface).navigationBarsPadding().height(54.dp)) {
        CampusSection.entries.forEach { page ->
            val active = page == selected
            val color = if (active) th.accent else th.textSecondary
            Column(Modifier.weight(1f).fillMaxHeight().testTag("nav-" + page.name)
                .clickable { onSelect(page) }, horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Box(Modifier.size(46.dp, 26.dp).clip(RoundedCornerShape(16.dp))
                    .background(color.copy(alpha = if (active) 0.14f else 0f)), contentAlignment = Alignment.Center) {
                    Icon(page.glyph, null, Modifier.size(21.dp), tint = color)
                }
                Text(page.title, color = if (active) th.textPrimary else th.textSecondary, fontSize = 11.sp,
                    lineHeight = 16.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

private data class Shortcut(val action: String, val title: String, val icon: SheetGlyph, val symbol: ImageVector? = null)
private val shortcuts = listOf(
    Shortcut("evaluation","课程评教",SheetGlyph.Edit,Icons.Default.RateReview),
    Shortcut("enrollment","网上选课",SheetGlyph.Book,Icons.AutoMirrored.Filled.MenuBook),
    Shortcut("rooms","找空教室",SheetGlyph.School,Icons.Default.MeetingRoom),
    Shortcut("map","校园地图",SheetGlyph.Place),
    Shortcut("electricity","查电费",SheetGlyph.Account,Icons.Default.Bolt), // keep the saved shortcut id; it opens the meter
    Shortcut("chat","南林助手",SheetGlyph.Mail),
    Shortcut("chaoxing","学习通",SheetGlyph.Book,Icons.AutoMirrored.Filled.Assignment),
    Shortcut("exams","考试安排",SheetGlyph.Clock),
    Shortcut("grades","课程成绩",SheetGlyph.Book),
    Shortcut("selection","选课结果",SheetGlyph.Visible),
    Shortcut("notices","学院通知",SheetGlyph.Notification),
    Shortcut("balance","饭卡余额",SheetGlyph.Account),
    Shortcut("bills","消费账单",SheetGlyph.Calendar),
    Shortcut("loans","在借图书",SheetGlyph.Book),
    Shortcut("bus","校车班次",SheetGlyph.Clock),
    Shortcut("courts","羽球空场",SheetGlyph.Place),
    Shortcut("leave","请假进度",SheetGlyph.Edit),
    Shortcut("icard","一卡通",SheetGlyph.Account),
    Shortcut("week","教学周",SheetGlyph.Calendar)
)

@Composable
private fun DashCard(th: AppColors, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = th.surface,
        border = BorderStroke(1.dp, th.divider.copy(alpha = .42f))) {
        Column(Modifier.padding(horizontal=14.dp,vertical=12.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
private fun DashHeading(title: String, action: String, th: AppColors, click: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold, color = th.textPrimary)
        TextButton(onClick = click,modifier=Modifier.height(40.dp)) {
            Text(action, fontSize = 13.sp, color=androidx.compose.ui.graphics.lerp(th.accent,th.textPrimary,0.46f))
        }
    }
}

internal fun handleHomeMeterShortcut(id: String, bound: Boolean, needsLogin: Boolean, busy: Boolean,
    showReading: () -> Unit, refresh: () -> Unit, open: (String) -> Unit) {
    if (id != "electricity" && id != "powerWeb") { open(id); return }
    if (!bound || needsLogin) { open("powerWeb"); return }
    showReading()
    if (!busy) refresh()
}

@Composable
internal fun HomeMeterHeader(th: AppColors, bound: Boolean, needsLogin: Boolean, busy: Boolean,
    onRefresh: () -> Unit, onBindOrLogin: () -> Unit, split:Boolean=false, paired:Boolean=false) {
    DashHeading(if(split) "宿舍剩余电量" else "宿舍电费余额", when {
        !bound -> "绑定宿舍"
        needsLogin -> "去登录"
        busy -> "刷新中"
        paired -> "刷新两路"
        split -> "刷新电量"
        else -> "刷新余额"
    }, th) {
        handleHomeMeterShortcut("electricity", bound, needsLogin, busy, {}, onRefresh, { onBindOrLogin() })
    }
}

@Composable
private fun Shortcuts(th: AppColors, all: Boolean, onOpen: (String) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("campus_dashboard", Context.MODE_PRIVATE)
    val defaults = shortcuts.take(4).map { it.action }
    var chosen by remember { mutableStateOf(prefs.getString("shortcuts", null)?.split(",")
        ?.filter { id -> shortcuts.any { it.action == id } }?.takeIf { it.isNotEmpty() } ?: defaults) }
    var editing by remember { mutableStateOf(false) }
    if (!all) DashHeading(if (editing) "选择 1 到 4 项" else "快捷服务", if (editing) "保存" else "编辑", th) {
        if (editing) {
            if (chosen.isEmpty()) chosen = defaults
            prefs.edit().putString("shortcuts", chosen.joinToString(",")).apply()
        }
        editing = !editing
    }
    val entries = if (all || editing) shortcuts else chosen.mapNotNull { id -> shortcuts.find { it.action == id } }
    DashCard(th) {
        val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
        val columns = if (largeText && (editing || all)) 3 else if (largeText) 2 else 4
        entries.chunked(columns).forEach { line ->
            Row(Modifier.fillMaxWidth()) {
                line.forEach { item ->
                    val colors = th.cardColors[(shortcuts.indexOf(item) * 5 + 1) % th.cardColors.size]
                    val selected = item.action in chosen
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .clickable {
                            if (!editing) onOpen(item.action)
                            else if (selected) chosen = chosen - item.action
                            else if (chosen.size < 4) chosen = chosen + item.action
                            else chosen = chosen.drop(1) + item.action
                        }.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(colors.first),
                            contentAlignment = Alignment.Center) {
                            if (item.symbol != null) Icon(item.symbol, null, Modifier.size(23.dp), tint = colors.second)
                            else SheetIcon(item.icon, colors.second, 23.dp)
                        }
                        Spacer(Modifier.height(5.dp))
                        Text((if (editing && selected) "✓ " else "") + item.title, fontSize = 12.sp, lineHeight = 18.sp,
                            textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                            color = if (editing && !selected) th.textSecondary else th.textPrimary)
                    }
                }
                if (line.size < columns) Spacer(Modifier.weight((columns - line.size).toFloat()))
            }
        }
        if (editing) Text("按选择顺序排列。选满后再选会替换最早一项。", fontSize = 12.sp, color = th.textSecondary)
    }
}

@Composable
private fun Tasks(th: AppColors) {
    val prefs = LocalContext.current.getSharedPreferences("campus_dashboard", Context.MODE_PRIVATE)
    var todos by remember { mutableStateOf(prefs.getString("tasks", "").orEmpty().lines().filter { it.length > 1 }) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    fun store(items: List<String>) {
        todos = items
        prefs.edit().putString("tasks", items.joinToString("\n")).apply()
    }
    DashHeading("我的待办 · " + todos.count { it.startsWith("0") }, if (editing) "完成" else "添加", th) { editing = !editing }
    DashCard(th) {
        if (editing) {
            CampusField("作业或提醒", draft) { draft = it.replace("\n", " ").take(120) }
            Button(onClick = { store(todos + ("0" + draft.trim())); draft = ""; editing = false },
                enabled = draft.isNotBlank()) { Text("保存待办") }
        }
        if (todos.isEmpty() && !editing) Text("暂无待办，点「添加」记录作业或提醒。", color = th.textSecondary, fontSize = 14.sp)
        todos.forEachIndexed { index, value ->
            val done = value.startsWith("1")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(done, { checked ->
                    store(todos.toMutableList().apply { this[index] = (if (checked) "1" else "0") + value.drop(1) })
                })
                Text(value.drop(1), Modifier.weight(1f), textDecoration = if (done) TextDecoration.LineThrough else null)
                if (done) TextButton(onClick = { store(todos.filterIndexed { i, _ -> i != index }) }) { Text("移除") }
            }
        }
    }
}

@Composable
internal fun CampusDashboard(section: CampusSection, th: AppColors, schedule: Schedule, today: LocalDate,
    week: Int, overview: String, modifier: Modifier, onOpen: (String) -> Unit) = key(section) {
    var now by remember(today) { mutableStateOf(LocalTime.now()) }
    LaunchedEffect(today) {
        while (true) {
            now = LocalTime.now()
            delay(60_000L - now.toNanoOfDay() / 1_000_000 % 60_000L)
        }
    }
    val sundayFirst = Repository.weekStartSunday
    val overrideWeek = Repository.weekOverride
    val homePlan = remember(schedule, today, now, sundayFirst, overrideWeek) {
        homeWeekPlan(schedule, today, now, sundayFirst, overrideWeek)
    }
    val courses = homePlan.todayCourses
    val times = CampusTimes.times(schedule.campus)
    fun start(c: Course) = c.startTime.ifBlank { times[c.startPeriod]?.first.orEmpty() }
    val stats = remember(overview) { readAcademicOverview(overview) }
    val greeting = when (now.hour) { in 5..11 -> "上午好"; in 12..17 -> "下午好"; else -> "晚上好" }
    val home = section == CampusSection.Home
    val profile = rememberHomeProfile()
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    Column(modifier.verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val welcome = if (profile.name.isEmpty()) greeting else greeting + "，" + profile.name
                Text(if (home) welcome else section.title, fontWeight = FontWeight.Bold, fontSize = 23.sp,
                    maxLines=1, overflow=TextOverflow.Ellipsis)
            }
            if (home) {
                IconButton({ onOpen("notices") }, Modifier.size(40.dp)) { Icon(Icons.Default.Notifications,"通知公告") }
                IconButton({ onOpen("overview") }, Modifier.size(40.dp)) { Icon(Icons.Default.Refresh,"刷新教务概览") }
                IconButton({ onOpen("settings") }, Modifier.size(40.dp)) { Icon(Icons.Default.Settings,"课表设置") }
            } else {
                TextButton(onClick = { onOpen("chat") }) { Text("南林助手") }
            }
        }
        Text(listOf(schedule.term, if (home) homePlan.week?.let { "第 $it 周" }.orEmpty() else "第 $week 周", today.monthValue.toString()+"月"+today.dayOfMonth+"日",
            dayName(today.dayOfWeek.value)).filter { it.isNotBlank() }.joinToString(" · "),
            color = th.textSecondary, fontSize = 13.sp, lineHeight = 17.sp)
        if (home) {
            val power = LocalPower.current
            HomeMeterHeader(th, power.record != null, power.needsLogin, power.busy,
                onRefresh = { power.onHome(force=true) }, onBindOrLogin = { onOpen("powerWeb") },
                split=power.record?.dorm?.xzMeter()!=null, paired=power.other!=null)
            var selecting by remember { mutableStateOf(false) }
            DashCard(th) {
                PowerReading(th, autoRefresh = true)
                OutlinedButton({selecting=true},Modifier.fillMaxWidth()) { Text("选择宿舍") }
            }
            if(selecting) DormEditor(power,fromHome=true,official={
                power.prepareManualSelection()
                onOpen("powerWeb")
            }) { selecting=false }
        }
        if (section == CampusSection.Me) DashCard(th) { ProfileRow(profile, th, schedule, onOpen) }
        if (home) {
            DashCard(th) {
                ProfileRow(profile, th, schedule, onOpen)
                val exams = stats.takeIf { it["date"] == today.toString() }?.get("exams")
                val lessons = courses.filter { it.day != 0 }.sumOf { it.endPeriod - it.startPeriod + 1 }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val metrics = listOf(Triple(courses.size.toString(), "今日课程", "timetable"),
                        Triple(stats["gpa"] ?: "—", "加权绩点", "grades"),
                        Triple(exams ?: "—", "待考科目", "exams"))
                    val hints = listOf(if (lessons == 0) "共 " + courses.size + " 项" else "共 $lessons 节",
                        stats["credits"]?.plus(" 学分") ?: "点击查询",
                        when(exams){null,"—" -> "点击查询"; "0" -> "暂无安排"; else -> "含今日"})
                    metrics.forEachIndexed { i, (value, label, action) ->
                        val tint = th.cardColors[(i*5+2) % th.cardColors.size]
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(tint.first.copy(alpha = .52f))
                            .clickable { onOpen(action) }
                            .padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(value, color=tint.second, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text(label, color = th.textPrimary, fontSize = 13.sp, lineHeight=18.sp)
                            Text(hints[i], color = th.textSecondary, fontSize = 11.sp, lineHeight=16.sp)
                        }
                    }
                }
            }
        }
        if (home) {
            val lesson = homePlan.lesson
            val shown = lesson?.course
            val color = if (shown != null) courseCardColor(shown.name,th) else th.cardColors[0]
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(color.first)
                .clickable { onOpen(if (schedule.courses.isEmpty()) "refresh" else "timetable") }.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val day = when (lesson?.date) {
                    null -> ""; today -> "今天"; today.plusDays(1) -> "明天"; else -> dayName(lesson.date.dayOfWeek.value)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (lesson == null) "本周课表" else if (homePlan.active) "正在上课" else "下一节课", Modifier.background(color.second.copy(alpha=.12f),
                        RoundedCornerShape(10.dp)).padding(horizontal=9.dp,vertical=2.dp),color=color.second,fontSize=12.sp,lineHeight=16.sp)
                    if (shown != null) Text(day+" · 第 "+shown.startPeriod+"–"+shown.endPeriod+" 节",color=color.second,fontSize=12.sp)
                }
                Text(shown?.name ?: homePlan.emptyText,
                    color = color.second, fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight=24.sp)
                if (lesson != null) Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    SheetIcon(SheetGlyph.Clock,color.second,14.dp)
                    Text(lesson.start.toString()+" – "+lesson.end,color=color.second,fontSize=13.sp)
                    if (lesson.course.location.isNotBlank()) {
                        Spacer(Modifier.width(4.dp))
                        SheetIcon(SheetGlyph.Place,color.second,15.dp)
                        Text(shortCourseLocation(lesson.course.location),color=color.second,fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
            val power = LocalPower.current
            Shortcuts(th, false) { id ->
                handleHomeMeterShortcut(id, power.record != null, power.needsLogin, power.busy,
                    showReading = { scope.launch { scroll.animateScrollTo(0) } },
                    refresh = { power.onHome(force=true) }, open = onOpen)
            }
            run {
                val portal = StudyPortal.Chaoxing
                val data = LocalStudy.current.lists[portal]
                val heading = "学习通 · 待交作业"
                DashHeading(heading + (data?.let { " (" + it.titles.size + ")" } ?: ""),
                    "学习中心",th) { onOpen(portal.key) }
                DashCard(th) {
                    if (data == null || data.titles.isEmpty()) {
                        Text(if (data == null) "尚未同步，点此打开作业列表" else "上次同步的页面没有待交作业",
                            Modifier.fillMaxWidth().clickable { onOpen(portal.key) }.padding(vertical=4.dp),
                            color = th.textSecondary,fontSize=14.sp)
                    }
                    data?.titles?.forEach { title ->
                        Row(Modifier.fillMaxWidth().clickable { onOpen(portal.key) }.padding(vertical=5.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                            Text(title, Modifier.weight(1f),fontSize=14.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Text("未完成", Modifier.background(th.accent.copy(alpha=.14f),RoundedCornerShape(9.dp))
                                .padding(horizontal=9.dp,vertical=4.dp),color=th.textPrimary,fontSize=12.sp)
                        }
                    }
                    if(data != null) Text("上次同步 " + data.synced, color=th.textSecondary,fontSize=11.sp)
                }
            }
            DashHeading("今日课程", "完整课表", th) { onOpen("timetable") }
            DashCard(th) {
                if (courses.isEmpty()) Text("本机课表今天没有安排", color = th.textSecondary)
                courses.forEach { c ->
                    Text(listOf(if (c.day == 0) "整周" else start(c), c.name, shortCourseLocation(c.location))
                        .filter { it.isNotBlank() }.joinToString("   "), fontSize = 14.sp)
                }
            }
            Tasks(th)
        } else if (section == CampusSection.Tools) {
            val power = LocalPower.current
            var selecting by remember { mutableStateOf(false) }
            Shortcuts(th, true) { id -> if (id=="electricity") selecting=true else onOpen(id) }
            if(selecting) DormEditor(power,official={
                power.prepareManualSelection()
                onOpen("powerWeb")
            },onSaved={onOpen("home")}) {selecting=false}
            Tasks(th)
        } else {
            val actions = listOf("account" to "校园账号", "refresh" to "导入或更新课表", "settings" to "课表设置",
                "model" to "助手与 API 配置", "status" to "校园服务自检")
            DashCard(th) {
                actions.forEach { (id, title) ->
                    Row(Modifier.fillMaxWidth().clickable { onOpen(id) }.padding(vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f))
                        SheetIcon(SheetGlyph.Arrow, th.textSecondary, 19.dp)
                    }
                }
            }
        }
    }
}
