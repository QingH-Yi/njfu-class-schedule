package com.njfu.schedule

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.LocalDate

internal val gradeTabs = linkedMapOf("grades" to "课程成绩","level" to "等级考试","exams" to "考试安排","selection" to "选课结果")

@Composable
internal fun AcademicScreen(th: AppColors, today: LocalDate, kind: String, revision: Int, modifier: Modifier,
    onKind: (String) -> Unit, onAccount: () -> Unit, onSummary: (AcademicReport) -> Unit,
    campusCall: CampusCall = CampusRuntime::run, readGate: AcademicReadGate = CampusAcademicReads.gate) {
    val ctx = LocalContext.current
    val login = remember(revision, Repository.user) { CampusSession.current(ctx) }
    SecureCampusWindow(login != null)
    var semester by remember(login?.user, kind) { mutableStateOf("") }
    val term = remember(login?.user,revision) { Repository.loadSchedule().term }
    val cacheKey = "academic:" + login?.user + ":" + (if (kind == "exams") "exams-v2" else kind) +
        (if (semester.isNotEmpty()) ":$semester" else if(term.isNotBlank()) ":default:$term" else "")
    val request = login?.let { AcademicRequest(it.user, kind, revision, today, semester) }
    val visibleRequest by rememberUpdatedState(request)
    val publish by rememberUpdatedState(onSummary)
    var examWeb by remember(cacheKey, revision) { mutableStateOf(false) }
    if (examWeb) StudyPage(if (kind=="selection") StudyPortal.SelectionWeb else StudyPortal.ExamWeb, th) { examWeb = false }
    var refresh by remember(cacheKey, revision) { mutableIntStateOf(0) }
    var data by remember(cacheKey,revision) {
        mutableStateOf(if (login == null) null else readAcademicReport(CampusVault.load(ctx,cacheKey)))
    }
    var note by remember(cacheKey,revision) { mutableStateOf("") }
    var pacing by remember(cacheKey,revision) { mutableStateOf("") }
    var busy by remember(request,refresh) { mutableStateOf(request != null) }
    var filter by remember(cacheKey,revision) { mutableStateOf("") }
    var needAuth by remember(cacheKey,revision) { mutableStateOf(login == null) }

    LaunchedEffect(request, refresh) {
        if (request == null || login == null) return@LaunchedEffect
        pacing = ""
        needAuth = false
        try {
            val received = CampusAcademicReads.report(ctx,login,today,kind,request.semester,term,campusCall,readGate)
            currentCoroutineContext().ensureActive()
            if (!request.stillCurrent(visibleRequest, CampusSession.current(ctx)?.user)) return@LaunchedEffect
            pacing = received.notice
            val answer = received.value?.raw?.let { CampusSession.queryReply(login,it) } ?: run {
                if (note.isEmpty() && data != null) note = "本次未重新核实。"
                return@LaunchedEffect
            }
            note = ""
            needAuth = answer.startsWith("REAUTH:")
            val verified = if (answer.startsWith("{")) readAcademicReport(answer, fresh = true) else null
            if (verified != null && verified.date == today.toString() && (request.semester.isEmpty() || verified.semester == request.semester)) {
                if (verified.missingBatches == 0 || data?.missingBatches != 0) data = verified
                else note = "本次只取得部分考试批次，未替换上次完整记录。"
                if (verified.missingBatches == 0) {
                    CampusVault.save(ctx,cacheKey,answer)
                    if (kind == "grades" || kind == "exams" && request.semester.isEmpty()) publish(verified)
                }
            } else {
                note = when {
                    needAuth -> answer.removePrefix("REAUTH:").trim().ifEmpty { "校园登录已过期，请重新登录。" }
                    answer.startsWith("{") || answer.startsWith("[") || answer.startsWith("<") ->
                        "教务结果未能完整显示，未覆盖原记录。诊断码 " + academicFormatCode(answer, kind) + "。"
                    else -> answer.ifEmpty { "未收到教务结果，请稍后重试。" }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (request.stillCurrent(visibleRequest, CampusSession.current(ctx)?.user))
                note = "本次查询未完成，请稍后重试。"
        } finally { busy = false }
    }
    AcademicBody(th, kind, modifier, data, note, busy, needAuth, login != null, filter,
        onKind, onAccount, { refresh++ }, { filter = it }, { examWeb = true },
        semester, academicTerms(today), { semester = it }, pacing)
}

/** All sections share one scrolling viewport so the rows stay reachable with a large font/IME. */
@Composable
internal fun AcademicBody(th: AppColors, kind: String, modifier: Modifier, data: AcademicReport?, note: String,
    busy: Boolean, needAuth: Boolean, signedIn: Boolean, filter: String, onKind: (String) -> Unit,
    onAccount: () -> Unit, refresh: () -> Unit, onFilter: (String) -> Unit, openExamWeb: () -> Unit,
    semester: String = "", terms: List<String> = emptyList(), onTerm: (String) -> Unit = {}, pacing: String = "") {
    val rows = remember(data, filter) { data?.matches(filter).orEmpty() }
    key(kind) {
        LazyColumn(modifier.testTag("academic-list"),
            contentPadding = PaddingValues(start=16.dp, end=16.dp, bottom=16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item("title") {
                Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically) {
                    Text("成绩", Modifier.weight(1f), fontSize=24.sp, fontWeight=FontWeight.Bold)
                    data?.date?.let { Text("上次更新 " + it, color=th.textSecondary, fontSize=12.sp) }
                    IconButton(refresh, enabled=signedIn && !busy) { Icon(Icons.Default.Refresh, "刷新" + gradeTabs[kind]) }
                }
            }
            item("tabs") {
                Column {
                    gradeTabs.entries.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            pair.forEach { (id,title) ->
                                FilterChip(selected=id==kind, onClick={ onKind(id) },
                                    label={ Text(title) }, modifier=Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            if (kind == "exams" || kind == "selection") item("official") {
                Column {
                    if (signedIn && terms.isNotEmpty()) Box {
                        var expanded by remember { mutableStateOf(false) }
                        OutlinedButton({ expanded = true }) { Text("切换学期 · " + semester.ifBlank { "教务默认" }) }
                        DropdownMenu(expanded, { expanded = false }, modifier=Modifier.heightIn(max=320.dp)) {
                            (listOf("") + terms).forEach { term ->
                                DropdownMenuItem(text={ Text(term.ifBlank { "教务默认" }) },
                                    onClick={ expanded = false; onTerm(term) })
                            }
                        }
                    }
                    TextButton(openExamWeb) { Text("到官方教务核对" + gradeTabs[kind]) }
                }
            }
            if (busy) item("progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (signedIn) item("pacing") {
                Text(pacing.ifBlank { if (busy) SCHOOL_READ_PROGRESS + (if (data != null) " 下方为上次记录。" else "") else "同项完整结果保留 60 秒；查询未完成时请稍候再试。" },
                    color=th.textSecondary,fontSize=12.sp)
            }
            if (note.isNotBlank()) item("notice") {
                Column {
                    Text(note, color=th.textSecondary)
                    if (data != null) Text(if (data.missingBatches == 0) "显示上次成功查询的记录，并非本次结果。"
                        else "仍显示上一次查询的部分记录。", color=th.textSecondary)
                }
            }
            if (needAuth) item("account") {
                Column {
                    if (!signedIn) Text("登录校园账号后查看" + gradeTabs[kind] + "。", color=th.textSecondary)
                    Button(onAccount) { Text(if (signedIn) "验证校园账号并继续" else "登录校园账号") }
                }
            }
            if (data != null) {
                if (data.missingBatches > 0) item("partial") {
                    Text("仅显示已读到的考试，另有 ${data.missingBatches} 个批次未能读取。请到官方教务核对。未覆盖完整记录。",
                        color=MaterialTheme.colorScheme.error)
                }
                if (kind == "grades") item("summary") {
                    Surface(color=th.cardColors[0].first,shape=RoundedCornerShape(18.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("加权绩点  " + (data.gpa ?: "—") + "     学分  " + (data.credits ?: "—"),
                                fontSize=18.sp,fontWeight=FontWeight.Bold,color=th.cardColors[0].second)
                            Text("按有绩点的最高成绩加权，供参考",fontSize=12.sp,color=th.cardColors[0].second)
                        }
                    }
                }
                item("filter") { CampusField("搜索课程、学期或科目",filter,change=onFilter) }
                if ((kind == "exams" || kind == "selection") && data.semester != null) item("semester") { Text("教务学期 " + data.semester, color=th.textSecondary) }
                if (kind == "selection" && data.selectionLog) item("selectionLog") {
                    Text("学校此页提供选课操作记录，不等于已选成功；请核对学校给出的选课状态。", color=th.textSecondary)
                }
                if (rows.isEmpty()) item("empty") {
                    val message = when {
                        filter.isNotBlank() -> "没有匹配的记录"
                        note.isNotBlank() -> "上次查询无记录，本次未能核实"
                        else -> data.emptyReason ?: "暂无相关记录"
                    }
                    Text(message,color=th.textSecondary)
                }
                items(rows) { row ->
                    val name = listOf("课程名称","课程名","考试名称","考试项目","科目").firstOrNull { it in row } ?: row.keys.first()
                    val score = listOf("成绩","总评","总评成绩","分数").firstOrNull { it in row && it != name }
                    Surface(color=th.surface,shape=RoundedCornerShape(16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(15.dp)) {
                            Row {
                                Text(row.getValue(name),Modifier.weight(1f),fontWeight=FontWeight.Bold)
                                if(score!=null) Text(row.getValue(score),fontWeight=FontWeight.Bold,fontSize=19.sp,color=th.cardColors[0].second)
                            }
                            val important = when(kind) {
                                "exams" -> listOf("考试日期","考试时间","起止时间","考场","考试地点","考试场地","教室","座位号","座位")
                                "selection" -> listOf("选课状态","学分","上课时间","上课地点")
                                else -> emptyList()
                            }
                            important.forEach { k -> row[k]?.let { Text("$k  $it",fontSize=15.sp) } }
                            val details = row.filterKeys { it!=name && it!=score && it !in important }.entries.joinToString("   "){ it.key+" "+it.value }
                            if (details.isNotEmpty()) Text(details,color=th.textSecondary,fontSize=13.sp)
                        }
                    }
                }
            }
        }
    }
}
