package com.njfu.schedule

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

internal const val SCHOOL_HUB = "https://ehall.njfu.edu.cn/"
private const val JWXT_HOME = "https://jwxt.njfu.edu.cn/jsxsd/framework/xsMainV.jsp"

internal enum class StudyPortal(val key: String, val title: String, val address: String, val domain: String) {
    Evaluation("evaluation","课程评教",JWXT_HOME,"njfu.edu.cn"),
    Enrollment("enrollment","网上选课",JWXT_HOME,"njfu.edu.cn"),
    ExamWeb("examWeb","官方考试安排","https://jwxt.njfu.edu.cn/jsxsd/xsks/xsksap_query","njfu.edu.cn"),
    SelectionWeb("selectionWeb","官方选课结果","https://jwxt.njfu.edu.cn/jsxsd/xkgl/xsxkjgcx","njfu.edu.cn"),
    Chaoxing("chaoxing","学习通","https://i.chaoxing.com/","chaoxing.com");

    val assignments get() = this == Chaoxing
    val queryPage get() = this == ExamWeb || this == SelectionWeb
    fun allows(url: Uri): Boolean {
        val host = url.host.orEmpty().lowercase()
        return url.scheme == "https" && url.userInfo == null && url.port in listOf(-1,443) &&
            (host == domain || host.endsWith(".$domain"))
    }
}

internal data class AssignmentList(val synced: String, val titles: List<String>) {
    fun encode() = JsonArray().apply { add(synced); titles.forEach { add(it) } }.toString()
    companion object {
        fun decode(raw: String?) = runCatching {
            val parts = JsonParser.parseString(raw ?: return null).asJsonArray.map { it.asString }
            AssignmentList(parts.first(), parts.drop(1))
        }.getOrNull()
        fun fromPage(raw: String): AssignmentList? = runCatching {
            val data = JsonParser.parseString(raw).asJsonObject
            if (!data["list"].asBoolean) return null
            val titles = data["titles"].asJsonArray.map { it.asString.trim().take(96) }
                .filter { it.isNotBlank() }.distinct().take(100)
            if (titles.isEmpty() && data["empty"]?.asBoolean != true) return null
            AssignmentList(LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm")), titles)
        }.getOrNull()
    }
}

internal class StudyStore(private val ctx: android.content.Context, private val owner: String) {
    private fun key(portal: StudyPortal) = "assignments:$owner:" + portal.key
    val lists = mutableStateMapOf<StudyPortal,AssignmentList>()
    init {
        StudyPortal.entries.filter { it.assignments }.forEach { p ->
            AssignmentList.decode(CampusVault.load(ctx,key(p)))?.let { lists[p] = it }
        }
    }
    fun save(portal: StudyPortal, data: AssignmentList?) {
        if (data == null) lists.remove(portal) else lists[portal] = data
        CampusVault.save(ctx,key(portal),data?.encode())
    }
}
internal val LocalStudy = staticCompositionLocalOf<StudyStore> { error("No study store") }

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun StudyPage(portal: StudyPortal, th: AppColors, close: () -> Unit) {
    if (!remember { SchoolSession.isolated() }) {
        AlertDialog(onDismissRequest = close, title = { Text(portal.title) },
            text = { Text(SchoolSession.UPDATE_WEBVIEW) },
            confirmButton = { val context = LocalContext.current; TextButton({ visit(context, if(portal.assignments || portal.queryPage) portal.address else SCHOOL_HUB) }) { Text("用浏览器打开官方入口") } },
            dismissButton = { TextButton(close) { Text("返回") } })
        return
    }
    val ctx = LocalContext.current
    val store = LocalStudy.current
    val school = LocalPower.current
    val script = remember { ctx.assets.open("study.js").bufferedReader().use { it.readText() } }
    val structure = remember { ctx.assets.open("academic-structure.js").bufferedReader().use { it.readText() } }
    val previewScript = remember { ctx.assets.open("academic-preview.js").bufferedReader().use { it.readText() } }
    var preview by remember(portal) { mutableStateOf<AcademicReport?>(null) }
    var navigation by remember { mutableIntStateOf(0) }
    var desktop by remember(portal) { mutableStateOf(!portal.assignments) }
    var hostView by remember { mutableStateOf<StudyBrowserHost?>(null) }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var busy by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf(if (portal.assignments) "打开未完成作业列表，点「同步本页」更新首页。"
        else if(portal == StudyPortal.ExamWeb) "请选择学期和考试批次，再点学校网页里的查询。"
        else if(portal == StudyPortal.SelectionWeb) "这是只读的选课结果查询。请选择要核对的学期，再点学校网页里的查询。"
        else "登录后可点「定位菜单」，也可在教务网页内自己选择。选课、评教均由本人提交。") }
    var back by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf(Uri.parse(portal.address).host.orEmpty()) }
    fun inspect(web: WebView) {
        val uri = Uri.parse(web.url ?: return)
        if (portal.queryPage || !portal.allows(uri) || uri.host == "uia.njfu.edu.cn") return
        web.evaluateJavascript("($script)('" + portal.key + "')") { raw ->
            if (browser !== web) return@evaluateJavascript
            if (!portal.assignments) {
                if (raw == "true") {
                    note = "已用绿框标出菜单，请亲自点击进入。选课和评教均由本人提交。"
                } else note = "当前页面没有匹配的菜单，请登录后在教务系统查找。"
                return@evaluateJavascript
            }
            val list = AssignmentList.fromPage(raw ?: "null")
            if (list == null) note = "未识别到作业列表，已保留原记录。请打开待交作业页再同步。"
            else {
                store.save(portal,list)
                note = "本页已同步，待完成 " + list.titles.size + " 项。"
            }
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        BackHandler(enabled = back) { hostView?.back() }
        preview?.let { report ->
            AlertDialog(onDismissRequest = { preview = null },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text("本页可读记录 · " + report.rows.size) },
                text = {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item { Text("仅显示网页当前页识别到的行，不保存。请核对学期、批次或选课状态。") }
                        items(report.rows) { row ->
                            Column {
                                Text(row["课程名称"].orEmpty(), style=MaterialTheme.typography.titleMedium)
                                row.forEach { (k,v) -> if (k != "课程名称") Text("$k  $v") }
                            }
                        }
                    }
                }, confirmButton = { TextButton({ preview = null }) { Text("返回网页") } })
        }
        Column(Modifier.fillMaxSize().background(th.surface).safeDrawingPadding().imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack,"返回") }
                Column(Modifier.weight(1f)) {
                    Text(portal.title, fontSize = 18.sp)
                    Text(host, fontSize = 11.sp, color = th.textSecondary)
                }
                IconButton({ browser?.reload() }) { Icon(Icons.Default.Refresh,"重新加载") }
                if(!portal.queryPage) TextButton({ browser?.let { inspect(it) } }) { Text(if (portal.assignments) "同步本页" else "定位菜单") }
                else TextButton({
                    val web=browser
                    if(web != null && Uri.parse(web.url.orEmpty()).host=="jwxt.njfu.edu.cn") {
                        web.evaluateJavascript("($structure)()") { raw ->
                            if(browser !== web) return@evaluateJavascript
                            val counts=runCatching { JsonParser.parseString(raw).asJsonArray.map { it.asInt } }.getOrNull()
                            note=if(counts?.size==8 && counts.all { it in 0..99 })
                                "本机结构码：" + (if(portal==StudyPortal.ExamWeb) "EW2" else "SW2") + "-" + counts.joinToString(".") +
                                "（仅页面结构计数，不含姓名、学号或课程；反馈时只需这个码）。"
                            else "未取得页面结构；请等教务查询结果显示后重试。"
                        }
                    } else note="尚未进入教务结果页；先完成校方验证。此处不会读取登录页。"
                }) { Text("本页诊断") }
            }
            Text(note,Modifier.padding(horizontal = 16.dp, vertical = 6.dp),fontSize = 13.sp,lineHeight = 18.sp)
            if (portal.queryPage) TextButton(enabled = !busy, onClick = {
                val web = browser ?: return@TextButton
                val url = web.url.orEmpty()
                if (Uri.parse(url).host != "jwxt.njfu.edu.cn") {
                    note = "请先在教务网页中完成查询。"
                    return@TextButton
                }
                val revision = navigation
                val kind = if (portal == StudyPortal.ExamWeb) "exams" else "selection"
                web.evaluateJavascript("($previewScript)('$kind')") { raw ->
                    if (browser !== web || navigation != revision || web.url != url) return@evaluateJavascript
                    preview = readAcademicReport(raw)?.takeIf { it.rows.isNotEmpty() }
                    if (preview == null) note = "还没读到可显示的行。请先在网页内查询，等表格出现后再试。"
                }
            }) { Text("阅读本页结果（仅本机预览）") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            AndroidView(modifier = Modifier.fillMaxWidth().weight(1f), factory = { context ->
                val prefs = context.getSharedPreferences("study_sites",0)
                val key = Repository.user + "-" + portal.domain
                val profile = if (!portal.assignments) school.schoolProfile()
                    else prefs.getString(key,null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(key,it).apply() }
                StudyBrowserHost(context, portal, profile, desktop,
                    changed = { view, loading, canBack ->
                        if (loading || browser !== view) { navigation++; preview = null }
                        browser=view; busy=loading; back=canBack
                        host=Uri.parse(view.url ?: portal.address).host.orEmpty()
                    },
                    finished = { _, _ -> }, warning = { note=it }).also { hostView=it }
            }, onRelease = { hostView=null; browser=null; it.release() })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton({ hostView?.home() }) { Text("平台首页") }
                if (!portal.assignments) TextButton({ hostView?.home(SCHOOL_HUB) }) { Text("融合门户") }
                if (!portal.assignments) TextButton({ desktop=!desktop; hostView?.displayMode(desktop) }) {
                    Text(if(desktop) "手机视图" else "桌面视图")
                }
                if (portal.assignments) TextButton({ store.save(portal,null); note = "已清除本机作业记录。" }) { Text("清除记录") }
                TextButton({ visit(ctx, if(portal.assignments || portal.queryPage) portal.address else SCHOOL_HUB) }) { Text("浏览器打开") }
            }
        }
    }
}
