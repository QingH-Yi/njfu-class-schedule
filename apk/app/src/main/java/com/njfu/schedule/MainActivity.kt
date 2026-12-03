package com.njfu.schedule

import android.annotation.SuppressLint
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.temporal.ChronoUnit
import java.util.Calendar

val colorTickSignal = mutableIntStateOf(0)

class MainActivity : ComponentActivity() {

    private val refreshSignal = mutableStateOf(0)
    private var bgWebView: WebView? = null
    private var bgGrab: BgGrab? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Repository.init(this)

        // 覆盖安装（版本号变了且不是首次安装）：**不再清空本地课表**。
        // 旧数据由 loadSchedule 的宽松解析兜底，不会崩；清空反而会在"重抓失败/需重新登录"时
        // 让用户看到空课表（曾把用户数据弄丢）。改为直接保留旧课表，稍后用教务数据覆盖合并。
        val verCode = try {
            packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (e: Exception) {
            0
        }
        val upgraded = Repository.appVersion != 0 && Repository.appVersion != verCode
        Repository.appVersion = verCode

        setContent { ScheduleApp(refreshSignal) }
        // 打开时自动更新课表（尽力而为，依赖已保存的登录会话）；
        // 覆盖安装后的第一次打开即使关了自动更新也强制抓一次，保证数据是干净的
        if (Repository.hasCredentials() && (Repository.autoUpdate || upgraded)) {
            runBackgroundUpdate()
        }
    }

    /**
     * 后台更新：优先纯 HTTP 抓取（2~3 秒），失败（验证码/网络/教务改版）自动回退
     * 到 WebView 抓取。成功才覆盖本地课表，失败保持原样。
     */
    private fun runBackgroundUpdate() {
        // ---- 路径一：纯 HTTP（有保存的账号密码才能走 CAS 密码登录）----
        if (Repository.hasCredentials()) {
            Thread {
                try {
                    val result = HttpGrabber.grab(
                        Repository.user, Repository.pass, Repository.loadSchedule().term,
                        Repository.httpCookies
                    ) { status -> Log.d(TAG, "HTTP抓取: $status") }
                    // 课表入库
                    val parsed = JwxtParser.parseHtml(result.tableHtml)
                    if (parsed != null && parsed.courses.isNotEmpty()) {
                        Repository.httpCookies = HttpGrabber.cookieSnapshot()
                        Repository.replaceCourses(parsed.courses, parsed.term,
                            keepEdited = Repository.editedCourses().isNotEmpty())
                        // 学分
                        result.creditHtml?.let { creditHtml ->
                            try {
                                val credits = JwxtParser.parseCredits(creditHtml)
                                if (credits.isNotEmpty()) {
                                    val merged = Repository.mergeCreditsRounds(listOf(credits))
                                    Repository.applyCredits(merged)
                                }
                            } catch (_: Exception) {}
                        }
                        runOnUiThread { refreshSignal.value++ }
                        Log.d(TAG, "HTTP抓取成功: ${parsed.courses.size} 门课")
                        return@Thread
                    }
                    throw Exception("解析为空")
                } catch (e: Exception) {
                    Log.d(TAG, "HTTP抓取失败，回退 WebView: ${e.message}")
                    runOnUiThread { runBackgroundUpdateWebView() }
                }
            }.start()
            return
        }
        runBackgroundUpdateWebView()
    }

    /**
     * 后台无界面 WebView 抓取更新（HTTP 失败时的兜底）：加载教务门户（含课表预览），
     * 若会话有效则直接抓；会话过期则尝试用保存的账号自动登录后再抓。
     * 成功才覆盖本地课表，失败保持原样。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun runBackgroundUpdateWebView() {
        try {
            val wv = WebView(this)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.userAgentString = DESKTOP_UA
            val grab = BgGrab()
            bgGrab = grab
            wv.addJavascriptInterface(grab, "AndroidGrab")
            bgWebView = wv

            // 挂到 1x1 不可见容器，保证 JS 定时器能运行
            val holder = FrameLayout(this).apply { alpha = 0f }
            holder.addView(wv, FrameLayout.LayoutParams(1, 1))
            addContentView(holder, FrameLayout.LayoutParams(1, 1))

            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    // 登录页的验证码框/节流检查是异步的，分批多试几次自动登录；
                    // 统一认证手机版模板会常驻渲染验证码输入框（未必真的要求填写），
                    // 所以不因它存在而跳过——若真需要验证码，提交失败无害，用户手动接管。
                    for (d in longArrayOf(300, 3000, 8000)) {
                        wv.postDelayed({ autoLoginOnce(wv) }, d)
                    }
                    // 登录跳转+课表渲染耗时不确定，分批多试几次抓取。
                    // 会话有效时页面 1~2s 内就渲染完，首抓提前到 1.8s（原来白等 4s）；
                    // 抓早了页面没就绪就抓不到，由后续轮次兜住；第 4 轮 12s 再兜一次，
                    // 多一轮机会凑满三轮（RoundCollector 满了以后多余的会被自动忽略）。
                    for (d in longArrayOf(1800, 3600, 6400, 12000)) {
                        wv.postDelayed({
                            try {
                                wv.evaluateJavascript(GRAB_JS, null)
                                CookieManager.getInstance().flush()
                            } catch (_: Exception) {}
                        }, d)
                    }
                }
            }
            // 会话过期时该页会跳统一认证（service 带完整回跳地址），登录后回到门户。
            // 入口走门户（framework/xsMainV.jsp，内嵌课表预览 iframe）：2026-11 选课期起
            // 直接访问 xskb_list.do 会被教务拦截，门户内的课表页/课表预览反而可达，
            // GRAB_JS 会遍历 iframe 抓到课表。
            wv.loadUrl(Repository.jwUrl.ifEmpty { "https://jwxt.njfu.edu.cn/jsxsd/framework/xsMainV.jsp" })
            // 兜底释放（只在抓取/爬学分卡死时才会等到这一刻；成功路径完成后会主动释放）
            wv.postDelayed({ destroyBgWebView() }, 25000L)
        } catch (e: Exception) {
            // 忽略：仍是上次保存的课表
        }
    }

    /** 在当前页面尝试一次自动登录：只在登录输入框为空时填写（见 autoLoginJs）。
     *  提交成功后回到门户入口（GRAB_JS 会遍历 iframe 抓到课表/课表预览）。 */
    private fun autoLoginOnce(wv: WebView) {
        val u = Repository.user
        val p = Repository.pass
        if (u.isEmpty() || p.isEmpty()) return
        wv.evaluateJavascript(autoLoginJs(u, p)) { r ->
            if (r.contains("submitted")) {
                wv.postDelayed({
                    try {
                        wv.loadUrl(Repository.jwUrl.ifEmpty { "https://jwxt.njfu.edu.cn/jsxsd/framework/xsMainV.jsp" })
                    } catch (_: Exception) {}
                }, 1500)
            }
        }
    }

    private fun destroyBgWebView() {
        val wv = bgWebView ?: return
        bgWebView = null
        try {
            wv.stopLoading()
            (wv.parent as? FrameLayout)?.let { it.removeAllViews() }
            wv.destroy()
        } catch (_: Exception) {}
    }

    /** Activity 销毁时释放后台抓取用的 WebView，避免它和 25s 兜底定时器一起泄漏 */
    override fun onDestroy() {
        destroyBgWebView()
        super.onDestroy()
    }

    inner class BgGrab {
        // 每轮收 (签名, 解析结果)：签名三轮一致才采纳 results[0]
        private val tableRounds = RoundCollector<Pair<String, ParseResult>>()
        private val creditRounds = RoundCollector<Map<String, String>>()
        private var roundsStarted = false

        @JavascriptInterface
        fun receive(html: String) {
            val result = JwxtParser.parseHtml(html) ?: return
            if (result.courses.isEmpty()) return
            val done = tableRounds.offer(tableSignature(result) to result)
            if (!done) return
            // 三轮各查缺补漏后合并入库（一轮没抓全的课由其它轮补上）
            val r = unionRoundResults(tableRounds.all.map { it.second })
            // 用户手动改过课表：保留修改，别被教务覆盖
            Repository.replaceCourses(r.courses, r.term, keepEdited = Repository.editedCourses().isNotEmpty())
            runOnUiThread {
                refreshSignal.value++
                startCreditRounds(r.term.ifEmpty { Repository.loadSchedule().term })
            }
        }

        /** 收到一轮个人中心课表 HTML（悬停浮层 div.item-box 里带「学分：X」） */
        @JavascriptInterface
        fun receiveKb(html: String) {
            if (html.isEmpty()) return
            val map = try {
                JwxtParser.parseCredits(html)
            } catch (e: Exception) {
                emptyMap<String, String>()
            }
            if (!creditRounds.offer(map)) return
            // 三轮完全一致的课名才采纳，防止爬错
            val merged = Repository.mergeCreditsRounds(creditRounds.all)
            Repository.applyCredits(merged)
            runOnUiThread {
                refreshSignal.value++
                destroyBgWebView()
            }
        }

        /** 三轮学分抓取只启动一次（GRAB_JS 会多次回传课表） */
        fun markRoundsStarted(): Boolean = synchronized(this) {
            if (roundsStarted) false else { roundsStarted = true; true }
        }
    }

    /** 课表抓到后连爬学分（个人中心课表接口），多轮查缺补漏合并后写库 */
    private fun startCreditRounds(term: String) {
        val wv = bgWebView ?: return
        val grab = bgGrab ?: return
        if (!grab.markRoundsStarted()) return
        try { wv.evaluateJavascript(loadKbJs(term), null) } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "HttpGrabber"
        /** GitHub 用户名（改名后统一在这里改） */
        const val GITHUB_USER = "QingH-Yi"
        /** 站点主页 */
        const val SITE_URL = "https://qingh-yi.github.io/njfu-class-schedule/"
        /** GitHub 仓库主页（教程/设置页展示，检查更新也指向这里） */
        const val GITHUB_URL = "https://github.com/$GITHUB_USER/njfu-class-schedule"
        private const val RELEASE_API =
                "https://api.github.com/repos/$GITHUB_USER/njfu-class-schedule/releases/latest"

        fun currentVersionName(ctx: android.content.Context): String = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }

        /** remote 是否比 current 新（支持 "v1.2.1" / "1.2" 等写法） */
        fun isNewerVersion(remote: String, current: String): Boolean {
            fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
                .split(".").map { seg -> seg.filter { it.isDigit() }.toIntOrNull() ?: 0 }
            val a = parts(remote)
            val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        /** 拉取 GitHub 最新 Release 的 (版本号, 链接, 公告正文)。国内网络可能连不上，失败返回 null 静默跳过 */
        fun fetchLatestRelease(): Triple<String, String, String>? {
            var conn: HttpURLConnection? = null
            return try {
                conn = URL(RELEASE_API).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "njfu-class-schedule")
                if (conn.responseCode != 200) return null
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.optString("tag_name")
                if (tag.isEmpty()) null
                else Triple(
                    tag,
                    json.optString("html_url").ifEmpty { GITHUB_URL },
                    json.optString("body")
                )
            } catch (e: Exception) {
                null
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }

        /** 桌面 UA：统一认证/教务会给手机 UA 返回另一套页面模板，自动登录只适配桌面版 */
        const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        /** 抓取当前页面（含同源 iframe）里最像课表的表格 HTML。
         *  find() 认准两种课表结构：
         *  ① 标准课表页（.kbcontent/.kbcontent1 格子，字段带 title 标注）；
         *  ② 门户/个人中心课表（span.box 可见卡 + div.item-box 浮层）——解析器按
         *     "box 里的 教师：X + item-box 全字段" 配对解析（2026-11-07 起 App 入口走
         *     门户，选课期 xskb_list.do 被教务拦截时靠它抓数据）。 */
        const val GRAB_JS = """(function(){function find(doc){try{
var kb=doc.querySelector('.kbcontent,.kbcontent1');
var lb=doc.querySelectorAll('span.box').length>=3&&doc.querySelectorAll('div.item-box').length>=3;
if(!kb&&!lb)return false;}catch(e){return false;}
var ts=doc.querySelectorAll('table');
for(var i=0;i<ts.length;i++){var tx=ts[i].textContent||'';
if(/周\s*期|星期|Week/.test(tx)&&ts[i].querySelectorAll('td').length>15)return true;}return false;}
function walk(win,d){try{if(d>4)return null;if(find(win.document))return win.document.documentElement.outerHTML;
for(var i=0;i<win.frames.length;i++){var r=walk(win.frames[i],d+1);if(r)return r;}}catch(e){}return null;}
var h=walk(window,0);if(h)AndroidGrab.receive(h);})();"""
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleApp(refreshState: MutableState<Int>) {
    val context = LocalContext.current
    var schedule by remember { mutableStateOf(Repository.loadSchedule()) }
    // 课程颜色版本号：调色盘选色时递增，触发网格重绘（SharedPreferences 变化不触发 Compose）
    var showSettings by remember { mutableStateOf(false) }
    var gridView by remember { mutableStateOf(true) }
    var detail by remember { mutableStateOf<Course?>(null) }
    var editTarget by remember { mutableStateOf<Course?>(null) }
    var deleteTarget by remember { mutableStateOf<Course?>(null) }
    var addReq by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) } // 星期,节次,查看的周
    var showTutorial by remember { mutableStateOf(Repository.showTutorial) }
    // 情侣课表：TA 的课表（解析自本机保存的情侣码）+ 是否在网格里叠加显示
    var couplePartner by remember { mutableStateOf(Repository.partner()) }
    var coupleOn by remember { mutableStateOf(Repository.coupleView) }
    var showCouple by remember { mutableStateOf(false) }
    var partnerDetail by remember { mutableStateOf<Course?>(null) }
    // 课程点评：从详情弹窗进入，独立弹窗（列表 + 发布）
    var reviewTarget by remember { mutableStateOf<Course?>(null) }
    val coupleActive = coupleOn && couplePartner != null

    // 后台自动更新完成后刷新界面
    LaunchedEffect(refreshState.value) { schedule = Repository.loadSchedule() }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { schedule = Repository.loadSchedule() }

    val currentWeek = remember(schedule.termStartMonday, refreshState.value) {
        resolveCurrentWeek(schedule.termStartMonday)
    }
    val th = remember(refreshState.value) { currentAppColors(context) }

    // 后台检查新版本（GitHub Release），发现新版在顶部显示横条 + 弹"更新公告"（每版本弹一次）；连不上就算了
    var updateInfo by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    var showAnnouncement by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (Repository.checkUpdate) {
            val remote = withContext(Dispatchers.IO) { MainActivity.fetchLatestRelease() }
            if (remote != null &&
                MainActivity.isNewerVersion(remote.first, MainActivity.currentVersionName(context))
            ) {
                updateInfo = remote
                // 同一版本只自动弹一次，之后可从顶栏横条或设置里再看
                if (Repository.announcedTag != remote.first) showAnnouncement = true
            }
        }
    }

    MaterialTheme(
        colorScheme = if (th.dark)
            darkColorScheme(primary = th.accent, background = th.bg, surface = th.surface)
        else
            lightColorScheme(primary = th.accent, background = th.bg, surface = th.surface)
    ) {
    // 自定义背景图：用户上传的本机图片垫在最底层，上面盖一层半透明遮罩保证文字可读。
    // 未设置时就是原来的纯色背景（th.bg）。
    val bgUri = remember(refreshState.value) { Repository.backgroundImageUri }
    val bgDim = remember(refreshState.value) { Repository.backgroundDim }
    Box(Modifier.fillMaxSize().background(th.bg)) {
        if (bgUri.isNotEmpty()) {
            AppBackgroundImage(uri = bgUri, dim = bgDim)
        }
    // 注意：这里【不能】用 key(refreshState.value) 把整棵树重建——那会重置课表翻周位置、
    // 纵向滚动、正在输入的弹窗，表现为"滑到某周后（后台刷新一来）内容突然变了/实习消失"。
    // 改为就地更新 schedule（下方各 remember 都以 refreshState 为 key 重新读取设置）。
    Scaffold(
        containerColor = if (bgUri.isEmpty()) th.bg else Color.Transparent,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("南林课程表", fontWeight = FontWeight.Bold)
                        Text(
                            "第 $currentWeek 周 · ${CampusTimes.labels[schedule.campus] ?: "新庄"}",
                            fontSize = 12.sp, color = th.textSecondary
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { gridView = !gridView }) {
                        Icon(
                            if (gridView) Icons.Default.ViewList else Icons.Default.Apps,
                            contentDescription = "切换课表/列表视图"
                        )
                    }
                    var expanded by remember { mutableStateOf(false) }
                    IconButton(onClick = { expanded = true }) {
                        Icon(Icons.Default.Place, "切换校区")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        CampusTimes.labels.forEach { (key, label) ->
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(label)
                                        if (schedule.campus == key) {
                                            Spacer(Modifier.width(8.dp))
                                            Text("✓", color = th.accent)
                                        }
                                    }
                                },
                                onClick = {
                                    Repository.saveSchedule(schedule.copy(campus = key))
                                    schedule = Repository.loadSchedule()
                                    expanded = false
                                }
                            )
                        }
                    }
                    IconButton(onClick = {
                        launcher.launch(Intent(context, ImportActivity::class.java))
                    }) { Icon(Icons.Default.Refresh, "更新课表") }
                    // 情侣课表：未绑定时打开绑定弹窗；已绑定则一键开关 TA 的课程叠加
                    IconButton(
                        onClick = {
                            if (couplePartner == null) {
                                showCouple = true
                            } else {
                                coupleOn = !coupleOn
                                Repository.coupleView = coupleOn
                                Toast.makeText(
                                    context,
                                    if (coupleOn) "已开启情侣课表" else "已关闭情侣课表",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        modifier = Modifier.testTag("coupleButton")
                    ) {
                        Icon(
                            if (coupleActive) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = "情侣课表",
                            tint = if (coupleActive) PARTNER_TINT else th.textSecondary
                        )
                    }
                    IconButton(onClick = { showSettings = true }, modifier = Modifier.testTag("settingsButton")) {
                        Icon(Icons.Default.Settings, "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = th.surface,
                    titleContentColor = th.textPrimary,
                    actionIconContentColor = th.textSecondary
                )
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            updateInfo?.let { (v, url, _) ->
                Text(
                    "⬇️ 发现新版本 v$v，点此查看更新公告",
                    fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    color = Color.White,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(th.accent)
                        .clickable { showAnnouncement = true }
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
            // 情侣课表图例：粉色 = TA 的课，点整条打开管理
            if (coupleActive) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(PARTNER_TINT.copy(alpha = if (th.dark) 0.22f else 0.13f))
                        .clickable { showCouple = true }
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("❤️", fontSize = 12.sp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "情侣课表 · 粉色是 ${couplePartner?.name ?: "TA"} 的课",
                        fontSize = 11.5.sp, color = th.textPrimary, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                    )
                    Text("管理", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = th.accent)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // 自己还没课表、但已经绑定了 TA 的情侣码时，也进网格——不然看不到 TA 的课
                val hasAnyCourses = schedule.courses.isNotEmpty() ||
                    (coupleActive && couplePartner?.courses?.isNotEmpty() == true)
                if (!hasAnyCourses) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("📅", fontSize = 46.sp)
                            Spacer(Modifier.height(14.dp))
                            Text("还没有课表", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = th.textPrimary)
                            Spacer(Modifier.height(5.dp))
                            Text(
                                "从教务导入，或点网格空白格手动添加",
                                fontSize = 12.5.sp, color = th.textSecondary
                            )
                            Spacer(Modifier.height(20.dp))
                            Button(
                                onClick = { launcher.launch(Intent(context, ImportActivity::class.java)) },
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("去导入课表")
                            }
                        }
                    }
                } else {
                    // 课表 ↔ 列表 切换：淡入淡出 + 朝切换方向的轻微横滑，比硬切自然
                    AnimatedContent(
                        targetState = gridView,
                        transitionSpec = {
                            (fadeIn(tween(durationMillis = 220)) +
                                slideInHorizontally(tween(220)) { if (targetState) -36 else 36 })
                                .togetherWith(fadeOut(tween(durationMillis = 150)))
                        },
                        label = "viewSwitch"
                    ) { isGrid ->
                        if (isGrid) {
                            TimetableView(
                                schedule, currentWeek, th, settingsKey = refreshState.value,
                                onCourseClick = { detail = it },
                                onAddCourse = { d, p, w -> addReq = Triple(d, p, w) },
                                partner = couplePartner,
                                showPartner = coupleActive,
                                onPartnerClick = { partnerDetail = it }
                            )
                        } else {
                            // 分组+排序只在课表变化时算一次（原来在 LazyColumn 的 content lambda 里，每次重组重算）
                            val byDay = remember(schedule.courses) {
                                schedule.courses.groupBy { it.day }
                                    .mapValues { (_, l) -> l.sortedBy { it.startPeriod } }
                            }
                            // 列表视图是"全学期总览"：TA 的课全部列出，但标出哪些是本周要上的
                            // （不直接过滤——切到列表就是想看全貌；不标又会误以为这周都有课）
                            val partnerWeek = remember(couplePartner, schedule.termStartMonday, currentWeek) {
                                couplePartner?.let {
                                    CoupleCode.partnerWeek(schedule.termStartMonday, it.termStartMonday, currentWeek)
                                }
                            }
                            val partnerByDay: Map<Int, List<Course>> = remember(couplePartner, coupleActive) {
                                if (!coupleActive) emptyMap()
                                else couplePartner!!.courses.filter { it.day in 1..7 }
                                    .groupBy { it.day }
                                    .mapValues { (_, l) -> l.sortedBy { it.startPeriod } }
                            }
                            LazyColumn(
                                Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp)
                            ) {
                                for (day in 1..7) {
                                    val list = byDay[day].orEmpty()
                                    val plist = partnerByDay[day].orEmpty()
                                    if (list.isEmpty() && plist.isEmpty()) continue
                                    item(key = "h$day") {
                                        Text(
                                            dayName(day),
                                            fontWeight = FontWeight.Bold, fontSize = 16.sp,
                                            color = th.accent,
                                            modifier = Modifier.padding(vertical = 6.dp)
                                        )
                                    }
                                    items(list, key = { it.id }) { c ->
                                        CourseCard(c, schedule.campus, th)
                                    }
                                    if (plist.isNotEmpty()) {
                                        item(key = "ph$day") {
                                            Text(
                                                "❤️ ${couplePartner?.name ?: "TA"} 的课",
                                                fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                                                color = PARTNER_TINT,
                                                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
                                            )
                                        }
                                        items(plist, key = { "partner:${it.id}" }) { c ->
                                            // 本周要上的课正常显示，其余周次的淡一点（全学期总览里一眼看出哪些是这周的）
                                            val thisWeek = partnerWeek != null &&
                                                (c.weeks.isEmpty() || partnerWeek in c.weeks)
                                            PartnerCourseCard(
                                                c, couplePartner!!.campus, th,
                                                dimmed = !thisWeek,
                                                subtitle = if (thisWeek) null else "非本周 · ${weekLabel(c.weeks)}"
                                            ) {
                                                partnerDetail = c
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(schedule, th, onDone = {
            showSettings = false
            schedule = Repository.loadSchedule()
            refreshState.value++
        }, onShowTutorial = { showTutorial = true },
            partner = couplePartner,
            coupleOn = coupleActive,
            onOpenCouple = { showSettings = false; showCouple = true },
            onToggleCouple = { on -> coupleOn = on; Repository.coupleView = on })
    }

    // 情侣课表：绑定/导入/分享/解除
    if (showCouple) {
        CoupleDialog(
            schedule = schedule,
            th = th,
            onDismiss = { showCouple = false },
            onChanged = {
                couplePartner = Repository.partner()
                coupleOn = Repository.coupleView
            }
        )
    }

    // TA 的课：只读详情（不提供编辑/删除，避免误改对方课表）
    val pdCourse = partnerDetail
    val pdPartner = couplePartner
    if (pdCourse != null && pdPartner != null) {
        PartnerCourseDialog(pdPartner, pdCourse, th) { partnerDetail = null }
    }

    // 课程点评：按 (课名, 老师) 聚合，发布后立刻可见
    reviewTarget?.let { rc ->
        ReviewsDialog(course = rc.name, teacher = rc.teacher, th = th) { reviewTarget = null }
    }

    detail?.let { c0 ->
        // 保存后从存储里取最新（含 note/credit 字段）
        val c = schedule.courses.firstOrNull { it.id == c0.id } ?: c0
        // 课程颜色状态必须在 color 计算之前声明，否则点选色后标题栏不刷新
        var colorHue by remember(c.id) {
            mutableStateOf(Repository.courseColorHue(c.name))
        }
        val color = if (colorHue >= 0) cardColorFromHue(colorHue.toFloat(), th.dark)
                    else courseCardColor(c.name, th)
        var note by remember(c.id) { mutableStateOf(c.note ?: "") }
        // 学分只在"编辑"弹窗里改；详情页与其它行统一为只读展示（空值显——）
        val noteDirty = note.trim() != (c.note ?: "")
        // 同名课在本周的其他上课时间（如周三/周五都上 → 逐行列出）
        val sameName = schedule.courses
            .filter { it.name == c.name && it.day != 0 }
            .sortedWith(compareBy({ it.day }, { it.startPeriod }))
        MacDialog(color = th.surface, onDismissRequest = { detail = null }) { close ->
            Column(Modifier.fillMaxWidth()) {
                // 课程色头部：课名 + 时间
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(color.first)
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                c.name, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                                color = color.second, modifier = Modifier.weight(1f, fill = false)
                            )
                            if (c.day == 0) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "实习", fontSize = 9.sp, color = color.second,
                                    modifier = Modifier
                                        .background(Color.White.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                // 信息区 + 备忘录放进有上限的可滚动区域：字段多或小屏时也不裁切、不互相挤
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    // 规格：详情固定显示 节次/教室/老师/周次/学分；没数据显 "——"（不编造，学分可自己填）
                    if (c.day == 0) InfoRow("⏰", "安排", "整周（周一至周五）", th)
                    else PeriodRows(c, sameName, schedule.campus, th)
                    InfoRow("📍", "教室", c.location.ifEmpty { "——" }, th)
                    InfoRow("👨‍🏫", "老师", c.teacher.ifEmpty { "——" }, th)
                    InfoRow("🔁", "周次", weekLabel(c.weeks), th)
                    InfoRow("🎓", "学分", c.credit.orEmpty().ifEmpty { "——" }, th)
                    // 课程点评入口：唯一会上网的功能，只在服务端配好时显示
                    if (ReviewApi.enabled) {
                        Spacer(Modifier.height(8.dp))
                        ReviewEntryRow(c, th) { reviewTarget = c }
                    }
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = th.divider, thickness = 1.dp)
                    Spacer(Modifier.height(10.dp))
                    Text("📝 备忘录", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = th.textSecondary)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        note, { note = it },
                        placeholder = {
                            Text(
                                "记点什么…（作业、考试、带书）",
                                fontSize = 12.sp, color = th.textSecondary.copy(alpha = 0.7f)
                            )
                        },
                        textStyle = LocalTextStyle.current.copy(fontSize = 13.sp, color = th.textPrimary),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 74.dp).testTag("detailNoteField")
                    )
                    Spacer(Modifier.height(8.dp))
                    // 课程自定义颜色调色盘
                    Text("🎨 课程颜色", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = th.textSecondary)
                    Spacer(Modifier.height(6.dp))
                    // FlowRow 自动换行放 20 个色圆
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        COURSE_COLOR_HUES.forEach { hue ->
                            val isSelected = colorHue == hue.toInt()
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (hue < 0) Color.Transparent
                                        else cardColorFromHue(hue, th.dark).first
                                    )
                                    .border(
                                        width = if (isSelected) 2.5.dp else 1.5.dp,
                                        color = if (isSelected) th.textPrimary
                                                else cardColorFromHue(hue, th.dark).second.copy(alpha = 0.4f),
                                        shape = CircleShape
                                    )
                                    .clickable {
                                        Repository.setCourseColorHue(c.name, hue.toInt())
                                        colorHue = hue.toInt()
                                        colorTickSignal.intValue++   // 触发网格重绘
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (hue < 0) Text("🔄", fontSize = 12.sp)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (noteDirty) {
                        Text("未保存", fontSize = 11.sp, color = th.textSecondary)
                        Spacer(Modifier.width(8.dp))
                    }
                    TextButton(
                        enabled = noteDirty,
                        onClick = {
                            // 备忘录写回表格数据；学分在编辑弹窗里改
                            Repository.updateCourseMeta(c, note.trim(), c.credit ?: "")
                            schedule = Repository.loadSchedule()
                            detail = schedule.courses.firstOrNull { it.id == c.id } ?: c0
                        }
                    ) { Text("保存", color = if (noteDirty) th.accent else th.textSecondary) }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { editTarget = c }) {
                        Text("编辑", color = th.accent)
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { deleteTarget = c }, modifier = Modifier.testTag("detailDeleteButton")) {
                        Text("删除", color = dangerRed(th))
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = close) { Text("关闭", color = th.textSecondary) }
                }
            }
        }
    }

    // 编辑课程：可改节次 / 周次，并选择只改"本周"还是"整个学期"
    editTarget?.let { editing ->
        val cur = schedule.courses.firstOrNull { it.id == editing.id } ?: editing
        val sameName = sameNameCoursesThisWeek(schedule, cur, currentWeek)
        EditCourseDialog(
            course = cur, currentWeek = currentWeek, th = th,
            sameNameCourses = sameName,
            onDismiss = { editTarget = null },
            onConfirm = { name, teacher, location, credit, slots, weeks, onlyThisWeek, syncSameName ->
                if (slots.isEmpty() && cur.day != 0) {
                    // 时段全部清空 = 按所选范围删除（仅本周→拆周次；整学期→整门删，防重抓导回）
                    Repository.deleteCourse(cur, onlyThisWeek, currentWeek, syncSameName)
                } else if (syncSameName) {
                    Repository.editCourseSameName(cur, name, teacher, location, credit, slots, weeks, onlyThisWeek, currentWeek)
                } else {
                    Repository.editCourse(cur, name, teacher, location, credit, slots, weeks, onlyThisWeek, currentWeek)
                }
                schedule = Repository.loadSchedule()
                editTarget = null
                detail = null
                refreshState.value++   // 整界面重载，确保生效
            }
        )
    }

    // 删除课程：详情弹窗点「删除」→ 确认框里选范围（整个学期 / 仅本周），防误删
    deleteTarget?.let { del ->
        val cur = schedule.courses.firstOrNull { it.id == del.id } ?: del
        val sameName = sameNameCoursesThisWeek(schedule, cur, currentWeek)
        DeleteCourseDialog(
            course = cur, currentWeek = currentWeek, th = th,
            sameNameCourses = sameName,
            onDismiss = { deleteTarget = null },
            onConfirm = { onlyThisWeek, syncSameName ->
                Repository.deleteCourse(cur, onlyThisWeek, currentWeek, syncSameName)
                schedule = Repository.loadSchedule()
                deleteTarget = null
                detail = null
                refreshState.value++   // 整界面重载，确保生效
            }
        )
    }

    addReq?.let { (d, p, w) ->
        AddCourseDialog(
            day = d, period = p, viewedWeek = w, th = th,
            onDismiss = { addReq = null },
            onConfirm = { list ->
                Repository.addCourses(list, "")
                schedule = Repository.loadSchedule()
                addReq = null
                refreshState.value++
            }
        )
    }

    // 放在最后组合：弹窗窗口按加入顺序叠放，教程才能盖住设置弹窗
    if (showTutorial) {
        TutorialDialog(th = th, onDone = { showTutorial = false })
    }

    // 更新公告：发现新版本时自动弹一次（之后从横条/设置里可再看）
    if (showAnnouncement) {
        updateInfo?.let { (v, url, body) ->
            AnnouncementDialog(
                version = v, body = body, url = url, th = th,
                onDone = {
                    Repository.announcedTag = v
                    showAnnouncement = false
                }
            )
        }
    }
    }   // Box（背景图层）
    }   // MaterialTheme
}

/**
 * 更新公告弹窗：内容来自 GitHub Release 的公告正文（单一数据源，网页/软件内共用）。
 * 任何方式关闭都记为"已读"，同一版本不再自动弹。
 */
@Composable
fun AnnouncementDialog(version: String, body: String, url: String, th: AppColors, onDone: () -> Unit) {
    val context = LocalContext.current
    val display = body.replace("\r\n", "\n").replace("**", "").trim()
    MacDialog(color = th.surface, onDismissRequest = onDone) { close ->
        Column(Modifier.fillMaxWidth()) {
            DialogHeader(th, "🎉 更新公告", "📢")
            Spacer(Modifier.height(2.dp))
            Text(
                version.removePrefix("v").removePrefix("V").let { "南林课程表 v$it" },
                fontSize = 12.sp, fontWeight = FontWeight.Medium, color = th.accent
            )
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (display.isEmpty()) {
                    Text(
                        "本次更新以修复与优化为主，详情见 GitHub Release。",
                        fontSize = 13.sp, lineHeight = 18.sp, color = th.textPrimary
                    )
                } else {
                    Text(
                        display,
                        fontSize = 13.sp, lineHeight = 19.sp, color = th.textPrimary
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
            HorizontalDivider(color = th.divider, thickness = 1.dp)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { close() }) { Text("我知道了", color = th.textSecondary) }
                Spacer(Modifier.width(6.dp))
                Button(
                    shape = RoundedCornerShape(12.dp),
                    onClick = {
                        openUrl(context, url)
                        close()
                    }
                ) { Text("去下载") }
            }
        }
    }
}

/**
 * 自定义背景图：把用户选择的本机图片铺满，并盖一层"按主题色/明暗"的半透明遮罩，
 * 保证上面的课表文字仍然清晰。uri 读取失败（图片被删/权限失效）就静默不画，退回纯色背景。
 */
@Composable
fun AppBackgroundImage(uri: String, dim: Int) {
    val context = LocalContext.current
    val bitmap = remember(uri) {
        runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use {
                BitmapFactory.decodeStream(it)
            }
        }.getOrNull()
    }
    if (bitmap == null) return
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
    )
    // 遮罩：dim 越高越不透明（越淡），保证文字可读
    val a = (dim.coerceIn(0, 100) / 100f)
    Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = a * 0.85f)))
}

/**
 * 课程格内的文字：显示【课程名 + 教室 + 老师】。
 * 教室：有就显示，没有（如在线课）就不显示；老师：始终显示。
 * 字号自适应——测量各块换行后的总高度，选一个能塞进格子、又尽量大的字号，
 * 保证课名、教室、老师都完整显示、不把某一行裁掉。
 */
@Composable
fun CourseCellText(
    name: String, location: String, teacher: String,
    textColor: Color, bodyAlpha: Float
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current.density
    BoxWithConstraints(Modifier.padding(4.dp)) {
        val maxWpx = (maxWidth.value * density).toInt().coerceAtLeast(1)
        val availH = maxHeight.value
        // 字号选择结果按 (内容, 格子尺寸) 缓存：滑动/翻周重组时不再对每个格子重新测量（性能）
        val (chosenName, chosenSub) = remember(name, location, teacher, maxWpx, availH) {
            // 从大字号往小试，选第一个能塞下"课名 + 教室 + 老师"的字号
            val nameSizes = listOf(11f, 10.5f, 10f, 9.5f, 9f, 8.5f, 8f, 7.5f)
            var cn = 7.5f
            var cs = 6.5f
            for (ns in nameSizes) {
                val ss = (ns - 1.5f).coerceAtLeast(6.5f)
                fun h(text: String, sz: Float, bold: Boolean): Int = if (text.isEmpty()) 0 else measurer.measure(
                    AnnotatedString(text),
                    style = TextStyle(
                        fontSize = sz.sp, lineHeight = (sz + 1.5f).sp,
                        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal
                    ),
                    constraints = androidx.compose.ui.unit.Constraints(maxWidth = maxWpx)
                ).size.height
                val totalDp = (h(name, ns, true) + h(location, ss, false) + h(teacher, ss, false)) / density
                if (totalDp <= availH) { cn = ns; cs = ss; break }
            }
            cn to cs
        }
        Column {
            Text(
                name, fontSize = chosenName.sp, lineHeight = (chosenName + 1.5f).sp,
                fontWeight = FontWeight.SemiBold, color = textColor.copy(alpha = bodyAlpha)
            )
            if (location.isNotEmpty()) Text(
                location, fontSize = chosenSub.sp, lineHeight = (chosenSub + 1.5f).sp,
                color = textColor.copy(alpha = 0.82f * bodyAlpha)
            )
            if (teacher.isNotEmpty()) Text(
                teacher, fontSize = chosenSub.sp, lineHeight = (chosenSub + 1.5f).sp,
                color = textColor.copy(alpha = 0.78f * bodyAlpha)
            )
        }
    }
}

@Composable
fun CourseCard(c: Course, campus: String, th: AppColors) {
    val times = CampusTimes.times(campus)
    val t1 = c.startTime.ifEmpty { times[c.startPeriod]?.first ?: "" }
    val t2 = c.endTime.ifEmpty { times[c.endPeriod]?.second ?: "" }
    val span = if (c.startPeriod == c.endPeriod) "第${c.startPeriod}节"
    else "第${c.startPeriod}-${c.endPeriod}节"
    Card(
        Modifier.padding(bottom = 8.dp).fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = th.surface)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                c.name, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = th.textPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            val info = buildList {
                add("⏰ $span" + if (t1.isNotEmpty() && t2.isNotEmpty()) "（$t1-$t2）" else "")
                if (c.location.isNotEmpty()) add("📍 ${c.location}")
                if (c.teacher.isNotEmpty()) add("👨‍🏫 ${c.teacher}")
                add("✅ ${weekLabel(c.weeks)}")
            }
            info.forEach { Text(it, fontSize = 12.sp, color = th.textSecondary) }
            if (!c.note.isNullOrEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text("📝 ${c.note}", fontSize = 12.sp, color = th.textPrimary)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimetableView(
    schedule: Schedule,
    currentWeek: Int,
    th: AppColors,
    settingsKey: Int,
    onCourseClick: (Course) -> Unit,
    onAddCourse: (day: Int, period: Int, viewedWeek: Int) -> Unit,
    partner: PartnerSchedule? = null,
    showPartner: Boolean = false,
    onPartnerClick: (Course) -> Unit = {}
) {
    val today = remember { LocalDate.now() }
    val pagerState = rememberPagerState(
        initialPage = (currentWeek - 1).coerceIn(0, 52),
        pageCount = { 53 }
    )
    // 横向翻周手感：默认要拖过半屏才翻页（snapPositionalThreshold=0.5）、吸附动画偏软。
    // 这里调"更灵敏 + 更跟手"：拖过约 1/3 屏就翻页，吸附用无回弹的中等刚度 spring（收得更利落）。
    val pagerFling = PagerDefaults.flingBehavior(
        state = pagerState,
        pagerSnapDistance = PagerSnapDistance.atMost(1),
        snapAnimationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        snapPositionalThreshold = 0.34f
    )
    val viewedWeek by remember { derivedStateOf { pagerState.currentPage + 1 } }
    val scope = rememberCoroutineScope()
    val slotH = 58.dp
    // 左列"节次/时间"与课表格子共用同一个纵向滚动状态，保证上下滑动时一起动、不错位
    val vs = rememberScrollState()
    var selectedKey by remember { mutableStateOf<String?>(null) }
    // 翻周时清除选中高亮
    LaunchedEffect(pagerState.currentPage) { selectedKey = null }
    // 一周起点可设为周日：列顺序变化，日期按 周日=该周最后一天 重排
    // 外观设置只读一次；settingsKey 变化（改了设置）时重读——原先靠整树重建生效，现在显式带 key
    val showOtherWeek = remember(settingsKey) { Repository.showOtherWeekCourses }
    val startSunday = remember(settingsKey) { Repository.weekStartSunday }
    val dayCols = remember(startSunday) { if (startSunday) listOf(7, 1, 2, 3, 4, 5, 6) else (1..7).toList() }
    // dates 已按显示顺序返回（周日起点=周日..周六），列 i 的日期就是 dates[i]，无需再旋转
    // 日期条对齐点：该周第一天在日期条上的 index（周日起点=该周周日，周一起点=该周周一）
    val weekStartIndex: (Int) -> Int = if (startSunday)
        { w -> 6 + (w - 1) * 7 } else { w -> 7 + (w - 1) * 7 }

    Column(Modifier.fillMaxSize()) {
        // 日期条：不可手动拖动（拖动太飘、停不住，已去掉），与课表"锁死"——
        // 课表横向滑到哪，日期条就同步跟到哪（7 天 = 1 周 = 1 页），全程对齐、不跳
        val headerState = rememberLazyListState(
            initialFirstVisibleItemIndex = weekStartIndex(currentWeek.coerceIn(1, 53)).coerceIn(0, 53 * 7 - 1)
        )
        // 日期条最左那天的"天序号"基准（周一=7、周日=6），把点选的日期换算成周次用
        val dayIndexBase = weekStartIndex(1)
        val stripStart = remember(schedule.termStartMonday) {
            try {
                LocalDate.parse(schedule.termStartMonday, DATE_FMT).minusDays(7)
            } catch (e: Exception) {
                null
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(46.dp), contentAlignment = Alignment.Center) {
                Text(
                    "第${viewedWeek}周", fontSize = 9.sp, fontWeight = FontWeight.Bold,
                    color = th.accent,
                    modifier = Modifier
                        .background(th.accent.copy(alpha = 0.15f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
            BoxWithConstraints(Modifier.weight(1f)) {
            // 每个日期格子的宽度 = 课表每列的宽度（都是"可用宽度 ÷ 7"）→ 日期和课程竖直方向严格对齐；
            // 切换 周一/周日 起点时两边一起左移/右移一列，始终对齐
            val cellW = maxWidth / 7f
            val cellPx = with(LocalDensity.current) { cellW.toPx() }.coerceAtLeast(1f)
            // 课表(pager)横向位置 → 日期条对应位置，逐帧连续锁死。
            // 用 requestScrollToItem（非阻塞、不挂起、只提交一次滚动请求）而不是 scrollToItem，
            // 避免每帧与 pager 抢布局（原先每帧一次 scrollToItem 是横向滑动掉帧的主因）。
            LaunchedEffect(pagerState, startSunday, cellPx) {
                val maxIdx = 53 * 7 - 1
                snapshotFlow { pagerState.currentPage + pagerState.currentPageOffsetFraction }.collect { p ->
                    val d = dayIndexBase + p * 7f
                    val idx = d.toInt().coerceIn(0, maxIdx)
                    val off = ((d - idx) * cellPx).toInt().coerceAtLeast(0)
                    try {
                        headerState.requestScrollToItem(idx, off)
                    } catch (e: Exception) {
                    }
                }
            }
            LazyRow(
                state = headerState,
                userScrollEnabled = false,
                modifier = Modifier.fillMaxWidth().testTag("dateStrip")
            ) {
            items(count = 53 * 7) { i ->
                val date = stripStart?.plusDays(i.toLong())
                // 当前显示的这一周 = 从 weekStartIndex(viewedWeek) 起的 7 天（与课表列顺序一致）
                val inViewed = i >= weekStartIndex(viewedWeek) && i < weekStartIndex(viewedWeek) + 7
                val isToday = date == today
                Column(
                    Modifier
                        .width(cellW)
                        .height(44.dp)
                        .background(if (inViewed) th.todayTint else Color.Transparent)
                        .clickable {
                            if (date != null) {
                                val ww = (((i - dayIndexBase) / 7) + 1).coerceIn(1, 53)
                                scope.launch { pagerState.animateScrollToPage(ww - 1) }
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        if (date == null) "" else if (isToday) "今天" else DAY_SHORT[date.dayOfWeek.value - 1],
                        fontSize = 11.sp, fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
                        color = if (isToday || inViewed) th.accent else th.textPrimary
                    )
                    Text(
                        date?.let { "${it.monthValue}/${it.dayOfMonth}" } ?: "",
                        fontSize = 9.sp, color = if (isToday) th.accent else th.textSecondary
                    )
                }
            }
            }
            }
        }
        HorizontalDivider(color = th.divider, thickness = 1.dp)

        // 滑到别的周时提示"回到本周"
        AnimatedVisibility(visible = viewedWeek != currentWeek) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "回到第 $currentWeek 周（本周）",
                    fontSize = 11.sp, color = th.accent,
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .background(th.accent.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
                        .clickable { scope.launch { pagerState.animateScrollToPage((currentWeek - 1).coerceIn(0, 52)) } }
                        .padding(horizontal = 12.dp, vertical = 3.dp)
                )
            }
        }

        Row(Modifier.weight(1f).fillMaxWidth()) {
            // 左列：节次 + 上课时间（与课表格子共用纵向滚动状态，上下滑动时一起动）
            Column(Modifier.width(46.dp).verticalScroll(vs)) {
                // 当前正上的节次整列只算一次（原来每节都重新解析时间，是滑动卡顿的一处）
                val nowP = if (viewedWeek == currentWeek) nowPeriodIndex(schedule.campus) else -1
                val campusTimes = CampusTimes.times(schedule.campus)
                for (p in 1..11) {
                    val isNow = p == nowP
                    Box(Modifier.height(slotH).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "$p", fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.Bold,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                            val t = campusTimes[p]
                            Text(
                                t?.first ?: "", fontSize = 8.sp, lineHeight = 10.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                            Text(
                                t?.second ?: "", fontSize = 8.sp, lineHeight = 10.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                        }
                    }
                }
                // 左列最下方：与右侧"安排"行对齐的标签（右侧行数多就一起变高，逐行对齐）。
                // 只在"当前查看的这一周确实有整周安排"时才显示（与右侧一致，没有就不占位）
                val bottomCount = remember(schedule.courses, viewedWeek) {
                    schedule.courses.count { it.day == 0 && (it.weeks.isEmpty() || viewedWeek in it.weeks) }
                }
                // TA 的整周安排会占用右侧额外的行，左列"安排"标签也要一起变高，保持逐行对齐
                val partnerBottomCount = remember(partner, showPartner, schedule.termStartMonday, viewedWeek) {
                    val p = partner
                    if (!showPartner || p == null) 0 else {
                        val w = CoupleCode.partnerWeek(schedule.termStartMonday, p.termStartMonday, viewedWeek)
                        if (w == null) 0
                        else p.courses.count { it.day == 0 && (it.weeks.isEmpty() || w in it.weeks) }
                    }
                }
                val bottomRows = (bottomCount + 4) / 5 + (partnerBottomCount + 4) / 5
                if (bottomRows > 0) {
                    Column {
                        repeat(bottomRows) { r ->
                            Box(Modifier.height(slotH * 0.78f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                if (r == 0) {
                                    Text("安排", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = th.textSecondary)
                                }
                            }
                        }
                    }
                }
            }
            // 左右滑动切换周次，每页一周的 7 列课程
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f).testTag("weekPager"),
                flingBehavior = pagerFling,
                beyondViewportPageCount = 1
            ) { page ->
                val week = page + 1
                val showOther = showOtherWeek
                val inWeek = remember(schedule.courses, week) {
                    schedule.courses.filter { it.weeks.isEmpty() || week in it.weeks }
                }
                val otherWeek = remember(schedule.courses, week, showOther) {
                    if (showOther) schedule.courses
                        .filter { it.weeks.isNotEmpty() && week !in it.weeks && it.day != 0 }
                    else emptyList()
                }
                val byDay = remember(inWeek) { inWeek.groupBy { it.day } }
                val othersByDay = remember(otherWeek) { otherWeek.groupBy { it.day } }
                // 情侣课表：按日历日期把我的周次换算成 TA 的周次，再取 TA 这一周要上的课
                val partnerWeek = remember(partner?.termStartMonday, schedule.termStartMonday, week) {
                    partner?.let {
                        CoupleCode.partnerWeek(schedule.termStartMonday, it.termStartMonday, week)
                    }
                }
                val partnerInWeek = remember(partner, showPartner, partnerWeek) {
                    if (!showPartner || partner == null || partnerWeek == null) emptyList()
                    else partner.courses.filter { it.weeks.isEmpty() || partnerWeek in it.weeks }
                }
                val partnerByDay = remember(partnerInWeek) { partnerInWeek.groupBy { it.day } }
                val dates = remember(schedule.termStartMonday, week, startSunday) {
                    weekDates(schedule.termStartMonday, week, startSunday)
                }
                Column(Modifier.fillMaxSize().verticalScroll(vs)) {
                    // 用 Column（不是 Box）纵向排列：11 节网格在上，"安排"行紧跟其下。
                    // 曾经用 Box 是为了把"整周实习"大卡片盖在网格上，那个叠加已移除；
                    // 若仍是 Box，子项默认贴顶堆叠，"安排"行会压到课表顶部（用户报的 bug）。
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().testTag("gridBody")) {
                            for ((i, d) in dayCols.withIndex()) {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(slotH * 11)
                                        .background(if (dates.getOrNull(i) == today) th.todayTint else Color.Transparent)
                                ) {
                                    Column(Modifier.fillMaxSize()) {
                                    // 键里必须带 d（星期几）：一周起点切换时每列位置对应的 d 变了，
                                    // 只按 week/inWeek 缓存会返回旧列的课（表现为"日期条换了、课表不动"）
                                    for (seg in remember(d, week, inWeek, otherWeek) {
                                        daySegments(byDay[d] ?: emptyList(), othersByDay[d] ?: emptyList())
                                    }) {
                                        val c = seg.course
                                        if (c != null) {
                                            check(colorTickSignal.intValue >= 0)  // Compose 依赖
                                            val color = courseCardColor(c.name, th)
                                            val dimmed = seg.dim
                                            val bodyAlpha = if (dimmed) 0.55f else 1f
                                            val cellSelected = !dimmed && selectedKey == "c:" + c.id
                                            // 选中：轻微回弹缩放 + 边框淡入（spring 收尾利落不拖沓）
                                            val cellScale by animateFloatAsState(
                                                targetValue = if (cellSelected) 0.955f else 1f,
                                                animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
                                                label = "cellSel"
                                            )
                                            val borderColor by animateColorAsState(
                                                targetValue = if (cellSelected) th.accent else Color.Transparent,
                                                animationSpec = tween(durationMillis = 140),
                                                label = "cellBorder"
                                            )
                                            Box(
                                                Modifier
                                                    .padding(horizontal = 1.dp, vertical = 2.dp)
                                                    .height(slotH * seg.span - 4.dp)
                                                    .fillMaxWidth()
                                                    .scale(cellScale)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(
                                                        if (dimmed) color.first.copy(alpha = 0.30f)
                                                        else color.first
                                                    )
                                                    .border(2.dp, borderColor, RoundedCornerShape(10.dp))
                                                    .pointerInput(c.id, dimmed) {
                                                        val key = "c:${c.id}"
                                                        detectTapGestures(
                                                            // 单击选中；选中后再次单击（或直接双击）= 打开详情
                                                            onTap = {
                                                                if (dimmed) onCourseClick(c)
                                                                else if (selectedKey == key) onCourseClick(c)
                                                                else selectedKey = key
                                                            },
                                                            onDoubleTap = { onCourseClick(c) }
                                                        )
                                                    }
                                            ) {
                                                // 课程格上显示【课程名 + 教室(有就显示) + 老师】。
                                                // 字号自适应，保证三样都完整显示、不裁掉老师。
                                                CourseCellText(
                                                    name = c.name,
                                                    location = c.location,
                                                    teacher = c.teacher,
                                                    textColor = color.second,
                                                    bodyAlpha = bodyAlpha
                                                )
                                                if (!c.note.isNullOrEmpty() && !dimmed) {
                                                    Text(
                                                        "📝", fontSize = 9.sp,
                                                        modifier = Modifier.align(Alignment.TopEnd).padding(3.dp)
                                                    )
                                                }
                                            }
                                        } else {
                                            // 空白格：单击选中、双击（或选中后再次单击）才添加课程
                                            val blankKey = "b:$d:${seg.start}"
                                            val blankSel = selectedKey == blankKey
                                            Box(
                                                Modifier
                                                    .padding(horizontal = 1.dp, vertical = 1.dp)
                                                    .height(slotH * seg.span - 2.dp)
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .then(if (blankSel) Modifier.border(2.dp, th.accent, RoundedCornerShape(8.dp)) else Modifier)
                                                    .testTag(blankKey)
                                                    .pointerInput(d, seg.start) {
                                                        detectTapGestures(
                                                            onTap = {
                                                                if (selectedKey == blankKey) onAddCourse(d, seg.start, week)
                                                                else selectedKey = blankKey
                                                            },
                                                            onDoubleTap = { onAddCourse(d, seg.start, week) }
                                                        )
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    "+", fontSize = 15.sp,
                                                    color = th.textSecondary.copy(alpha = if (blankSel) 0.75f else 0.25f)
                                                )
                                            }
                                        }
                                    }
                                    }
                                    // 情侣课表：TA 的课叠加在本列。
                                    // 与我的课同时段时改成底部横条，我的课名在上半部分仍完整可见。
                                    if (showPartner && partner != null) {
                                        for (pc in partnerByDay[d].orEmpty()) {
                                            val overlapOwn = (byDay[d] ?: emptyList()).any { oc ->
                                                oc.startPeriod <= pc.endPeriod && pc.startPeriod <= oc.endPeriod
                                            }
                                            PartnerCourseBlock(
                                                course = pc,
                                                overlapOwn = overlapOwn,
                                                slotH = slotH,
                                                th = th,
                                                modifier = Modifier.fillMaxWidth(),
                                                onClick = { onPartnerClick(pc) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        // 最底部区域：整周安排（实习/实验/课程设计）。
                        // 只显示"当前查看的这一周"确实要上的（周次命中），没有就整块不显示；
                        // 内容横跨【周一~周五】这 5 列，与上面网格的列严格对齐（切换周一/周日起点也跟着移）。
                        // 每行最多放 5 张卡，多出来的换行铺开——教务备注里几门实习/实验就全显示几门，一张不丢
                        val weekBottom = remember(schedule.courses, week) {
                            schedule.courses.filter { it.day == 0 && (it.weeks.isEmpty() || week in it.weeks) }
                        }
                        // TA 的整周安排（实习/实验）也铺在同一行，玫瑰色卡片 + ❤️ 区分
                        val partnerBottom = remember(partnerInWeek, showPartner) {
                            if (showPartner) partnerInWeek.filter { it.day == 0 } else emptyList()
                        }
                        if (weekBottom.isNotEmpty() || partnerBottom.isNotEmpty()) {
                            // 周日为起点时：周日占第 1 列 → 周一到周五整体右移 1 列，周六收尾
                            val leadCols = if (startSunday) 1f else 0f
                            val trailCols = if (startSunday) 1f else 2f
                            Column(Modifier.fillMaxWidth().testTag("bottomRow")) {
                                for (rowCards in weekBottom.chunked(5)) {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(slotH * 0.78f)
                                            .padding(vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (leadCols > 0f) Spacer(Modifier.weight(leadCols))
                                        Row(
                                            Modifier.weight(5f).fillMaxHeight().testTag("bottomCards"),
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            for (b in rowCards) {
                                                check(colorTickSignal.intValue >= 0)  // Compose 依赖
                                                val color = courseCardColor(b.name, th)
                                                Column(
                                                    Modifier
                                                        .weight(1f)
                                                        .fillMaxHeight()
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(color.first)
                                                        .clickable { onCourseClick(b) }
                                                        .padding(horizontal = 5.dp, vertical = 3.dp)
                                                ) {
                                                    Text(
                                                        b.name, fontSize = 9.5.sp, lineHeight = 11.sp,
                                                        fontWeight = FontWeight.SemiBold, color = color.second,
                                                        maxLines = 2, overflow = TextOverflow.Ellipsis
                                                    )
                                                    // 老师（有则带出）+ 周次
                                                    val sub = buildList {
                                                        if (b.teacher.isNotBlank()) add(b.teacher)
                                                        add(weekLabel(b.weeks))
                                                    }.joinToString(" · ")
                                                    Text(
                                                        sub, fontSize = 8.sp, lineHeight = 9.sp,
                                                        color = color.second.copy(alpha = 0.7f),
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                        if (trailCols > 0f) Spacer(Modifier.weight(trailCols))
                                    }
                                }
                                // TA 的整周安排：同样横跨周一~周五，玫瑰色底 + ❤️
                                for (rowCards in partnerBottom.chunked(5)) {
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(slotH * 0.78f)
                                            .padding(vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (leadCols > 0f) Spacer(Modifier.weight(leadCols))
                                        Row(
                                            Modifier.weight(5f).fillMaxHeight(),
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            for (b in rowCards) {
                                                PartnerBottomCard(b, th, Modifier.weight(1f)) {
                                                    onPartnerClick(b)
                                                }
                                            }
                                        }
                                        if (trailCols > 0f) Spacer(Modifier.weight(trailCols))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 一天 11 节的布局段：课程块 + 可点击的空白块（重叠时裁剪保证不越界）；dim=非本周半透明课 */
private data class GridSeg(val course: Course?, val start: Int, val span: Int, val dim: Boolean = false)

private fun daySegments(list: List<Course>, sub: List<Course> = emptyList()): List<GridSeg> {
    val segs = mutableListOf<GridSeg>()
    var cursor = 1
    // 同名且上下相邻的课先合并成一个跨节大格（仅显示层；不改数据）
    for (c in mergeSameNameVertical(list)) {
        val start = maxOf(c.startPeriod, cursor)
        val end = minOf(c.endPeriod, 11)
        if (end < start) continue
        if (start > cursor) segs.add(GridSeg(null, cursor, start - cursor))
        segs.add(GridSeg(c, start, end - start + 1))
        cursor = end + 1
    }
    if (cursor <= 11) segs.add(GridSeg(null, cursor, 11 - cursor + 1))
    if (sub.isEmpty()) return segs
    // 非本周课（半透明）：只填进本周课没占用的空段，不与本周课重叠
    val subs = sub.sortedBy { it.startPeriod }
    val filled = mutableListOf<GridSeg>()
    for (seg in segs) {
        if (seg.course == null) {
            val segEnd = seg.start + seg.span - 1
            val hit = subs.firstOrNull { it.endPeriod >= seg.start && it.startPeriod <= segEnd }
            if (hit != null) {
                val s = maxOf(hit.startPeriod, seg.start)
                val e = minOf(hit.endPeriod, segEnd)
                if (s <= e) {
                    if (s > seg.start) filled.add(GridSeg(null, seg.start, s - seg.start))
                    filled.add(GridSeg(hit, s, e - s + 1, dim = true))
                    if (e < segEnd) filled.add(GridSeg(null, e + 1, segEnd - e))
                    continue
                }
            }
        }
        filled.add(seg)
    }
    return filled
}

/**
 * 情侣课表：TA 的课程块叠加在我的课网格上。
 * 与我的课同时段时改成底部横条（overlapOwn），我的课名在上半部分仍完整可见。
 */
@Composable
private fun PartnerCourseBlock(
    course: Course,
    overlapOwn: Boolean,
    slotH: androidx.compose.ui.unit.Dp,
    th: AppColors,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = partnerCardColors(th.dark)
    val span = (course.endPeriod - course.startPeriod + 1).coerceAtLeast(1)
    val fullH = slotH * span - 4.dp
    // 与我的课同时段时：不缩窄（一格只有约 48dp，缩一半连课名都显示不全），
    // 改成“底部横条”盖在我的课下半部分——我的课名在上半部分仍完整可见。
    val blockH = if (overlapOwn) (slotH * span * 0.5f).coerceIn(24.dp, 64.dp) else fullH
    val top = slotH * (course.startPeriod - 1) +
        if (overlapOwn) (fullH - blockH).coerceAtLeast(0.dp) else 0.dp
    Box(
        modifier
            .offset(y = top)
            .padding(horizontal = 1.dp, vertical = 2.dp)
            .height(blockH)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.first.copy(alpha = 0.93f))
            .border(
                if (overlapOwn) 2.dp else 1.5.dp,
                PARTNER_TINT.copy(alpha = 0.8f),
                RoundedCornerShape(10.dp)
            )
            .testTag("partner:${course.id}")
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Column {
            Text(
                "❤️ ${course.name}",
                fontSize = 8.5.sp, lineHeight = 10.sp, fontWeight = FontWeight.SemiBold,
                color = colors.second,
                maxLines = when {
                    overlapOwn -> if (blockH >= 44.dp) 2 else 1
                    span >= 2 -> 2
                    else -> 1
                },
                overflow = TextOverflow.Ellipsis
            )
            val sub = buildList {
                if (course.location.isNotBlank()) add(course.location)
                if (course.teacher.isNotBlank()) add(course.teacher)
            }.joinToString(" · ")
            if (sub.isNotEmpty() && (!overlapOwn || blockH >= 34.dp)) {
                Text(
                    sub, fontSize = 7.sp, lineHeight = 8.5.sp,
                    color = colors.second.copy(alpha = 0.78f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 列表视图里 TA 的课程卡片（玫瑰色底，点开只读详情）。
 *  dimmed=true 表示这周不上（列表是全学期总览），整体淡化并标出实际周次 */
@Composable
fun PartnerCourseCard(
    c: Course,
    campus: String,
    th: AppColors,
    dimmed: Boolean = false,
    subtitle: String? = null,
    onClick: () -> Unit
) {
    val colors = partnerCardColors(th.dark)
    val times = CampusTimes.times(campus)
    val t1 = c.startTime.ifEmpty { times[c.startPeriod]?.first ?: "" }
    val t2 = c.endTime.ifEmpty { times[c.endPeriod]?.second ?: "" }
    val span = if (c.startPeriod == c.endPeriod) "第${c.startPeriod}节"
    else "第${c.startPeriod}-${c.endPeriod}节"
    Card(
        Modifier.padding(bottom = 8.dp).fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (dimmed) colors.first.copy(alpha = 0.45f) else colors.first
        )
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "❤️ ${c.name}", fontWeight = FontWeight.Bold, fontSize = 15.sp,
                    color = colors.second.copy(alpha = if (dimmed) 0.6f else 1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (subtitle != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        subtitle, fontSize = 10.sp, color = colors.second.copy(alpha = 0.75f),
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            val info = buildList {
                add("⏰ $span" + if (t1.isNotEmpty() && t2.isNotEmpty()) "（$t1-$t2）" else "")
                if (c.location.isNotEmpty()) add("📍 ${c.location}")
                if (c.teacher.isNotEmpty()) add("👨‍🏫 ${c.teacher}")
                if (subtitle == null) add("🗓️ ${weekLabel(c.weeks)}")
            }
            info.forEach {
                Text(
                    it, fontSize = 11.5.sp, lineHeight = 16.sp,
                    color = colors.second.copy(alpha = if (dimmed) 0.55f else 0.85f)
                )
            }
        }
    }
}

/** 网格底部「安排」行里 TA 的整周课程卡（实习/实验） */
@Composable
fun PartnerBottomCard(b: Course, th: AppColors, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = partnerCardColors(th.dark)
    Column(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.first)
            .border(1.dp, PARTNER_TINT.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 3.dp)
    ) {
        Text(
            "❤️ ${b.name}", fontSize = 9.5.sp, lineHeight = 11.sp,
            fontWeight = FontWeight.SemiBold, color = colors.second,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        val sub = buildList {
            if (b.teacher.isNotBlank()) add(b.teacher)
            add(weekLabel(b.weeks))
        }.joinToString(" · ")
        Text(
            sub, fontSize = 8.sp, lineHeight = 9.sp,
            color = colors.second.copy(alpha = 0.7f),
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

/** TA 的课程详情：只读，不提供编辑/删除 */
@Composable
fun PartnerCourseDialog(partner: PartnerSchedule, c: Course, th: AppColors, onDismiss: () -> Unit) {
    val times = CampusTimes.times(partner.campus)
    val timeText = if (c.day == 0) {
        if (c.isLab) "整周安排（实验）" else "整周安排（实习）"
    } else {
        val t1 = c.startTime.ifEmpty { times[c.startPeriod]?.first ?: "" }
        val t2 = c.endTime.ifEmpty { times[c.endPeriod]?.second ?: "" }
        val span = if (c.startPeriod == c.endPeriod) "第${c.startPeriod}节"
        else "第${c.startPeriod}-${c.endPeriod}节"
        "${dayName(c.day)} $span" + if (t1.isNotEmpty() && t2.isNotEmpty()) " · $t1-$t2" else ""
    }
    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.fillMaxWidth()) {
            DialogHeader(th, "${partner.name} 的课", "❤️")
            Spacer(Modifier.height(10.dp))
            InfoRow("📚", "课程", c.name, th)
            InfoRow("👨‍🏫", "老师", c.teacher, th)
            InfoRow("📍", "教室", c.location, th)
            InfoRow("⏰", "时间", timeText, th)
            InfoRow("🗓️", "周次", weekLabel(c.weeks), th)
            Spacer(Modifier.height(8.dp))
            Text(
                "这是 TA 的课表内容，只读；不会影响你自己的课表。",
                fontSize = 11.sp, lineHeight = 15.sp, color = th.textSecondary
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(onClick = close) { Text("关闭") }
            }
        }
    }
}

/**
 * 课程详情里的点评入口行：显示「⭐ 4.5 · 12 条」摘要，点开进点评弹窗。
 * 摘要异步拉，失败时只显示「查看点评」不报错（没网也能进弹窗看缓存/发布）。
 */
@Composable
private fun ReviewEntryRow(c: Course, th: AppColors, onClick: () -> Unit) {
    var summary by remember(c.name, c.teacher) { mutableStateOf<ReviewApi.ListResult?>(null) }
    LaunchedEffect(c.name, c.teacher) {
        val r = withContext(Dispatchers.IO) { ReviewApi.list(c.name, c.teacher) }
        if (r is ReviewApi.Result.Ok) summary = r.value
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(th.accent.copy(alpha = if (th.dark) 0.18f else 0.10f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("reviewEntry"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("💬", fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text("课程点评", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = th.textPrimary)
            val s = summary
            val pct = s?.recommendRate?.let { (it * 100).toInt() }
            Text(
                when {
                    s == null -> "看看别人推不推荐这门课"
                    s.total == 0 -> "还没有点评，来写第一条"
                    else -> "${pct ?: 0}% 推荐 · ${s.total} 条"
                },
                fontSize = 11.sp, color = th.textSecondary
            )
        }
        Text("匿名 · 云端", fontSize = 9.5.sp, color = th.textSecondary.copy(alpha = 0.8f))
        Spacer(Modifier.width(4.dp))
        SettingsChevron(th)
    }
}

/**
 * 课程点评弹窗：列表（按赞数排）+ 发布 + 点赞 + 删自己的。
 * 这是全 App 唯一联网的功能，顶部明示「匿名 · 上传到云端」。
 */
@Composable
fun ReviewsDialog(course: String, teacher: String, th: AppColors, onDismiss: () -> Unit) {
    var reviews by remember { mutableStateOf<List<ReviewApi.Review>>(emptyList()) }
    var recommendRate by remember { mutableStateOf<Double?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var composing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun reload() {
        loading = reviews.isEmpty()
        loadError = null
        scope.launch {
            when (val r = withContext(Dispatchers.IO) { ReviewApi.list(course, teacher) }) {
                is ReviewApi.Result.Ok -> {
                    reviews = r.value.reviews
                    recommendRate = r.value.recommendRate
                    loading = false
                }
                is ReviewApi.Result.Fail -> {
                    loadError = r.error
                    loading = false
                }
            }
        }
    }

    LaunchedEffect(course, teacher) { reload() }

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DialogHeader(th, "课程点评", "💬")
                Spacer(Modifier.weight(1f))
                Text("匿名 · 云端", fontSize = 10.sp, color = th.textSecondary)
            }
            Text(
                "$course" + if (teacher.isNotBlank()) " · $teacher" else "",
                fontSize = 12.sp, color = th.textSecondary, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(Modifier.height(10.dp))
            // 推荐率摘要
            Row(verticalAlignment = Alignment.CenterVertically) {
                val a = recommendRate
                if (a != null && reviews.isNotEmpty()) {
                    Text("👍", fontSize = 16.sp)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "${(a * 100).toInt()}%", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = th.accent
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("${reviews.size} 人推荐率", fontSize = 12.sp, color = th.textSecondary)
                } else {
                    Text(
                        if (loading) "加载中…" else "还没有点评",
                        fontSize = 13.sp, color = th.textSecondary
                    )
                }
                Spacer(Modifier.weight(1f))
                Button(
                    enabled = !composing,
                    onClick = { composing = true },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("reviewComposeBtn")
                ) { Text("写点评", fontSize = 12.sp) }
            }
            loadError?.let {
                Text(
                    "加载失败：$it", fontSize = 11.sp, color = dangerRed(th),
                    modifier = Modifier.padding(top = 4.dp).clickable { reload() }
                )
            }
            Spacer(Modifier.height(10.dp))

            if (composing) {
                ReviewComposer(
                    th = th,
                    onCancel = { composing = false },
                    onSubmit = { recommend, content ->
                        scope.launch {
                            val r = withContext(Dispatchers.IO) {
                                ReviewApi.post(course, teacher, recommend, content)
                            }
                            when (r) {
                                is ReviewApi.Result.Ok -> {
                                    composing = false
                                    Toast.makeText(context, "已发布", Toast.LENGTH_SHORT).show()
                                    reload()
                                }
                                is ReviewApi.Result.Fail ->
                                    Toast.makeText(context, r.error, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                )
            } else {
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (reviews.isEmpty() && !loading) {
                        Text(
                            "还没有人评价这门课。第一个写下你的感受吧——讲得怎么样、给分如何、要不要选。",
                            fontSize = 12.sp, lineHeight = 17.sp, color = th.textSecondary,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    }
                    reviews.forEach { rv ->
                        ReviewItem(
                            rv = rv, th = th,
                            onLike = {
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { ReviewApi.like(rv.id) }
                                    if (r is ReviewApi.Result.Ok) {
                                        reviews = reviews.map {
                                            if (it.id == rv.id)
                                                it.copy(liked = r.value.first, likes = r.value.second) else it
                                        }
                                    }
                                }
                            },
                            onDelete = {
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { ReviewApi.delete(rv.id) }
                                    if (r is ReviewApi.Result.Ok) {
                                        reviews = reviews.filter { it.id != rv.id }
                                        Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                                    } else if (r is ReviewApi.Result.Fail) {
                                        Toast.makeText(context, r.error, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                "点评匿名发布并保存在云端，不含学号。请勿填写个人信息，文明评价。",
                fontSize = 10.sp, lineHeight = 14.sp, color = th.textSecondary
            )
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("关闭", color = th.textSecondary) }
            }
        }
    }
}

/** 单条点评：推荐/不推荐标签 + 内容 + 赞 + 时间；自己的可删 */
@Composable
private fun ReviewItem(
    rv: ReviewApi.Review,
    th: AppColors,
    onLike: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = th.bg.copy(alpha = if (th.dark) 0.55f else 0.65f),
        border = BorderStroke(1.dp, th.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 推荐 / 不推荐：一眼区分，颜色跟着语义走
                val (label, fg, bg) = if (rv.recommend)
                    Triple("👍 推荐", Color(0xFF2E8B57), Color(0xFF2E8B57))
                else
                    Triple("👎 不推荐", Color(0xFFD2691E), Color(0xFFD2691E))
                Text(
                    label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = fg,
                    modifier = Modifier
                        .background(bg.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag(if (rv.recommend) "reviewTagRec" else "reviewTagNotRec")
                )
                Spacer(Modifier.weight(1f))
                Text(
                    ReviewApi.timeLabel(rv.createdAt),
                    fontSize = 10.sp, color = th.textSecondary
                )
                if (rv.mine) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "我", fontSize = 9.sp, color = th.accent,
                        modifier = Modifier
                            .background(th.accent.copy(alpha = 0.15f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                rv.content, fontSize = 12.5.sp, lineHeight = 18.sp,
                color = th.textPrimary, modifier = Modifier.testTag("reviewContent")
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${if (rv.liked) "❤️" else "🤍"} ${rv.likes}",
                    fontSize = 11.sp,
                    color = if (rv.liked) PARTNER_TINT else th.textSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onLike)
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                        .testTag("reviewLike")
                )
                Spacer(Modifier.weight(1f))
                if (rv.mine) {
                    Text(
                        "删除", fontSize = 11.sp, color = dangerRed(th),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onDelete)
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                            .testTag("reviewDelete")
                    )
                }
            }
        }
    }
}

/** 写点评：星级选择 + 多行输入；客户端先校验，服务端再兜底一次 */
/** 写点评：推荐/不推荐二选一 + 多行输入；客户端先校验，服务端再兜底一次 */
@Composable
private fun ReviewComposer(
    th: AppColors,
    onCancel: () -> Unit,
    onSubmit: (recommend: Boolean, content: String) -> Unit
) {
    // 默认不预选：让用户主动做选择，避免随手点发布
    var recommend by remember { mutableStateOf<Boolean?>(null) }
    var text by remember { mutableStateOf("") }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = th.accent.copy(alpha = if (th.dark) 0.12f else 0.08f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(10.dp)) {
            Text("这门课你推荐吗？", fontSize = 12.sp, color = th.textSecondary)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RecChoice(
                    label = "👍 推荐", selected = recommend == true,
                    color = Color(0xFF2E8B57), th = th, tag = "reviewChooseRec",
                    modifier = Modifier.weight(1f)
                ) { recommend = true }
                RecChoice(
                    label = "👎 不推荐", selected = recommend == false,
                    color = Color(0xFFD2691E), th = th, tag = "reviewChooseNotRec",
                    modifier = Modifier.weight(1f)
                ) { recommend = false }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { if (it.length <= 500) text = it },
                placeholder = {
                    Text(
                        "讲得怎么样？给分如何？（不要写学号、手机号等个人信息）",
                        fontSize = 11.5.sp, color = th.textSecondary.copy(alpha = 0.7f)
                    )
                },
                minLines = 3, maxLines = 6,
                shape = RoundedCornerShape(10.dp),
                textStyle = LocalTextStyle.current.copy(fontSize = 12.5.sp, color = th.textPrimary),
                modifier = Modifier.fillMaxWidth().testTag("reviewTextField")
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${text.length}/500", fontSize = 10.sp, color = th.textSecondary)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onCancel) { Text("取消", fontSize = 12.sp, color = th.textSecondary) }
                Spacer(Modifier.width(4.dp))
                Button(
                    enabled = text.isNotBlank() && recommend != null,
                    onClick = { onSubmit(recommend!!, text.trim()) },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("reviewSubmit")
                ) { Text("发布", fontSize = 12.sp) }
            }
        }
    }
}

/** 推荐/不推荐选择按钮：选中实底，未选中描边 */
@Composable
private fun RecChoice(
    label: String,
    selected: Boolean,
    color: Color,
    th: AppColors,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) color else color.copy(alpha = 0.08f))
            .border(1.5.dp, if (selected) color else color.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label, fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Color.White else th.textPrimary
        )
    }
}

/**
 * 情侣课表绑定/管理弹窗：
 * 1) 我的情侣码：昵称 + 一键复制/分享；
 * 2) 导入 TA 的情侣码：粘贴整段文字即可绑定；
 * 3) 已绑定时可开关叠加显示、解除绑定。
 * 全程只读写本机 SharedPreferences，不发起任何网络请求。
 */
@Composable
fun CoupleDialog(
    schedule: Schedule,
    th: AppColors,
    onDismiss: () -> Unit,
    onChanged: () -> Unit
) {
    val context = LocalContext.current
    var myName by remember { mutableStateOf(Repository.coupleMyName.ifBlank { "我" }) }
    var partner by remember { mutableStateOf(Repository.partner()) }
    var coupleView by remember { mutableStateOf(Repository.coupleView) }
    var importText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmUnbind by remember { mutableStateOf(false) }

    val myCode = remember(
        schedule.term, schedule.termStartMonday, schedule.campus, schedule.courses, myName
    ) { CoupleCode.encode(myName, schedule) }

    fun persistName() {
        Repository.coupleMyName = myName.trim().ifBlank { "我" }
    }

    /** 绑定时间的展示文本：今天 / 昨天 / N 天前 / 具体日期；没绑定过返回 null */
    fun boundTimeLabel(): String? {
        val at = Repository.coupleBoundAt
        if (at <= 0L) return null
        return try {
            val day = java.time.Instant.ofEpochMilli(at)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val today = LocalDate.now()
            val diff = ChronoUnit.DAYS.between(day, today)
            when {
                diff <= 0L -> "今天导入"
                diff == 1L -> "昨天导入"
                diff < 30L -> "${diff}天前导入"
                else -> day.format(DateTimeFormatter.ofPattern("M月d日")) + "导入"
            }
        } catch (_: Exception) {
            null
        }
    }

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DialogHeader(th, "情侣课表", "❤️")
                    Spacer(Modifier.weight(1f))
                    Text("仅存本机", fontSize = 10.sp, color = th.textSecondary)
                }
                Text(
                    "把你的课表变成情侣码发给 TA，同时导入 TA 的情侣码，" +
                        "就能在同一张课表里看到彼此的课。",
                    fontSize = 11.5.sp, lineHeight = 16.sp, color = th.textSecondary,
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                )

                val bound = partner
                if (bound != null) {
                    SectionTitle("已绑定", th.accent, "💑")
                    SettingsCard(th) {
                        // 课表会变（选课/调课）：标出这份情侣码是什么时候导入的，
                        // 让用户知道数据有多旧、该不该让 TA 重发一个
                        val boundDesc = buildString {
                            append("${bound.courses.size} 门课")
                            if (bound.term.isNotBlank()) append(" · ${bound.term}")
                            boundTimeLabel()?.let { append(" · $it") }
                        }
                        SettingsRow(
                            th, "❤️", PARTNER_TINT, "${bound.name} 的课表",
                            subtitle = boundDesc
                        )
                        SettingsDivider(th)
                        SettingsSwitchRow(
                            th, "👀", PARTNER_TINT, "在课表中显示 TA 的课",
                            coupleView,
                            { on ->
                                coupleView = on
                                Repository.coupleView = on
                                onChanged()
                            },
                            subtitle = "粉色卡片 = TA 的课；同时段时上下显示"
                        )
                        SettingsDivider(th)
                        if (!confirmUnbind) {
                            SettingsRow(
                                th, "🗑️", dangerRed(th), "解除绑定",
                                subtitle = "清除本机保存的 TA 的课表",
                                onClick = { confirmUnbind = true }
                            ) { SettingsChevron(th) }
                        } else {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)
                                    .testTag("coupleUnbindConfirm"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "确定解除绑定？", fontSize = 12.sp, color = dangerRed(th),
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = { confirmUnbind = false },
                                    modifier = Modifier.testTag("coupleUnbindCancel")
                                ) {
                                    Text("取消", fontSize = 12.sp, color = th.textSecondary)
                                }
                                TextButton(
                                    onClick = {
                                        Repository.clearPartner()
                                        partner = null
                                        coupleView = false
                                        confirmUnbind = false
                                        onChanged()
                                        Toast.makeText(context, "已解除情侣课表绑定", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.testTag("coupleUnbindOk")
                                ) { Text("解除", fontSize = 12.sp, color = dangerRed(th)) }
                            }
                        }
                    }
                }

                SectionTitle("我的情侣码", th.accent, "💌")
                SettingsCard(th) {
                    SettingField(
                        th, "📛", myName,
                        { myName = it.take(12); persistName() },
                        "我的昵称（TA 会看到）"
                    )
                    SettingsDivider(th)
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Text(
                            "情侣码（${schedule.courses.size} 门课）",
                            fontSize = 11.sp, color = th.textSecondary
                        )
                        Spacer(Modifier.height(4.dp))
                        // 只展示码的开头（完整内容点复制/分享），避免只读输入框内部滚动抢走弹窗手势
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.dp, th.divider, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            if (schedule.courses.isEmpty()) {
                                Text(
                                    "导入课表后这里会生成你的情侣码",
                                    fontSize = 10.sp, lineHeight = 14.sp, color = th.textSecondary
                                )
                            } else {
                                Text(
                                    myCode, fontSize = 10.sp, lineHeight = 14.sp,
                                    color = th.textPrimary, maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (schedule.courses.isEmpty()) {
                            Text(
                                "你还没有课表，先去导入/添加课程，情侣码才有内容",
                                fontSize = 10.sp, color = dangerRed(th),
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 空课表时码里没有任何课程，导入端会直接拒绝——这里也禁用，免得发出去对方用不了
                            val canShare = schedule.courses.isNotEmpty()
                            OutlinedButton(
                                enabled = canShare,
                                onClick = {
                                    persistName()
                                    ShareUtil.copy(context, myCode)
                                    Toast.makeText(context, "情侣码已复制", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("coupleCopy")
                            ) { Text("复制", fontSize = 12.sp) }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                enabled = canShare,
                                onClick = {
                                    persistName()
                                    ShareUtil.shareText(
                                        context, CoupleCode.shareText(myCode), "把情侣码发给 TA"
                                    )
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("coupleShare")
                            ) { Text("分享给 TA", fontSize = 12.sp) }
                            Spacer(Modifier.weight(1f))
                            Text("不含账号密码/备忘录", fontSize = 9.5.sp, color = th.textSecondary)
                        }
                    }
                }

                SectionTitle("导入 TA 的情侣码", th.accent, "📥")
                SettingsCard(th) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                        // 按钮放在输入框【上方】：输入长码时键盘弹起会盖住下方内容，
                        // 按钮在下面时用户得先收键盘才能点到"绑定"（实测踩到）。
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(
                                        android.content.Context.CLIPBOARD_SERVICE
                                    ) as? android.content.ClipboardManager
                                    val txt = cm?.primaryClip
                                        ?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)
                                        ?.coerceToText(context)?.toString().orEmpty()
                                    if (txt.isBlank()) {
                                        Toast.makeText(context, "剪贴板是空的", Toast.LENGTH_SHORT).show()
                                    } else {
                                        importText = txt
                                        error = null
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("从剪贴板粘贴", fontSize = 12.sp) }
                            Spacer(Modifier.weight(1f))
                            Button(
                                enabled = importText.isNotBlank(),
                                onClick = {
                                    val p = Repository.savePartnerCode(importText)
                                    if (p == null) {
                                        error = "情侣码无效：请确认完整复制了 NJFUCP1: 开头的一整段"
                                    } else {
                                        persistName()
                                        Repository.coupleView = true
                                        partner = p
                                        coupleView = true
                                        importText = ""
                                        error = null
                                        onChanged()
                                        Toast.makeText(
                                            context, "已绑定 ${p.name} 的课表", Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                modifier = Modifier.testTag("coupleBind")
                            ) { Text("绑定") }
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = importText,
                            onValueChange = { importText = it; error = null },
                            placeholder = {
                                Text("粘贴 TA 发来的「NJFUCP1:…」整段文字", fontSize = 12.sp)
                            },
                            minLines = 3,
                            maxLines = 5,
                            shape = RoundedCornerShape(10.dp),
                            textStyle = LocalTextStyle.current.copy(
                                fontSize = 11.sp, color = th.textPrimary
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = th.accent,
                                unfocusedBorderColor = th.divider,
                                cursorColor = th.accent
                            ),
                            modifier = Modifier.fillMaxWidth().testTag("coupleImportField")
                        )
                        error?.let {
                            Text(
                                it, fontSize = 11.sp, color = dangerRed(th),
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }

                Text(
                    "情侣码只包含课表内容（课程名/老师/教室/节次/周次），不含账号、密码和备忘录；" +
                        "在本机生成，不经过任何服务器。",
                    fontSize = 10.sp, lineHeight = 14.sp, color = th.textSecondary,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(onClick = close) { Text("完成") }
            }
        }
    }
}

/** 空白格点开的"手动添加课程"：可视化选时段（可多选组合）+ 每周/单周/双周/仅本周 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddCourseDialog(
    day: Int,
    period: Int,
    viewedWeek: Int,
    th: AppColors,
    onDismiss: () -> Unit,
    onConfirm: (List<Course>) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var teacher by remember { mutableStateOf("") }
    var loc by remember { mutableStateOf("") }
    var slots by remember { mutableStateOf(setOf(day to period)) }
    var mode by remember { mutableStateOf(0) } // 0每周 1单周 2双周 3仅本周
    val valid = name.isNotBlank() && slots.isNotEmpty()

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DialogHeader(th, "添加课程", "➕")
            Spacer(Modifier.height(10.dp))
            SettingField(th, "📚", name, { name = it }, "课程名（必填）", padded = false)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingField(th, "👨🏫", teacher, { teacher = it }, "老师", padded = false, modifier = Modifier.weight(1f))
                SettingField(th, "📍", loc, { loc = it }, "教室", padded = false, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Text("上课时间（点选 / 拖拽，可多选组合）", fontSize = 12.sp, color = th.textSecondary)
            Spacer(Modifier.height(4.dp))
            PeriodPicker(slots, th) { slots = it }
            Spacer(Modifier.height(12.dp))
            SegmentedControl(
                th, listOf("每周", "单周", "双周", "仅本周"), mode, { mode = it },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("取消", color = th.textSecondary) }
                Spacer(Modifier.width(6.dp))
                Button(shape = RoundedCornerShape(12.dp), enabled = valid, onClick = {
                    val weeks = when (mode) {
                        0 -> (1..20).toList()
                        1 -> (1..20).filter { it % 2 == 1 }
                        2 -> (1..20).filter { it % 2 == 0 }
                        else -> listOf(viewedWeek)
                    }
                    onConfirm(slotsToRuns(slots).map { (d, s, e) ->
                        Course(
                            id = UUID.randomUUID().toString().take(8),
                            name = name.trim(), teacher = teacher.trim(), location = loc.trim(),
                            day = d, startPeriod = s, endPeriod = e, weeks = weeks
                        )
                    })
                }) { Text("保存") }
            }
        }
    }
}

/** 编辑课程里的可视化选时段：7 列(星期) × 11 行(节次)，可连续点选 / 拖拽，多选组合出多个时段。
 *  右上角「放大」按钮可全屏放大选择，格子更大更好拖。 */
@Composable
fun PeriodPicker(selected: Set<Pair<Int, Int>>, th: AppColors, onChange: (Set<Pair<Int, Int>>) -> Unit) {
    var enlarged by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        // 标题行 + 放大按钮
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "点选 / 拖拽选时段 · 已选 ${selected.size} 节",
                fontSize = 11.sp, color = th.textSecondary, modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { enlarged = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text("⤢ 放大", fontSize = 12.sp, color = th.accent)
            }
        }
        Spacer(Modifier.height(2.dp))
        PeriodGrid(selected, th, onChange, cellW = 32.dp, cellH = 20.dp)
    }
    if (enlarged) {
        // 全屏放大：格子按屏幕尺寸铺开，好拖好点
        Dialog(onDismissRequest = { enlarged = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(color = th.surface, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxSize().padding(12.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("选择上课时间", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = th.textPrimary, modifier = Modifier.weight(1f))
                        TextButton(onClick = { enlarged = false }) { Text("完成", color = th.accent, fontWeight = FontWeight.Bold) }
                    }
                    Spacer(Modifier.height(10.dp))
                    // 用 BoxWithConstraints 让格子填满可用空间
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        val cw = (maxWidth - 22.dp) / 7f
                        val ch = (maxHeight - 20.dp) / 11f
                        PeriodGrid(selected, th, onChange, cellW = cw, cellH = ch)
                    }
                }
            }
        }
    }
}

/** 时段网格本体（列宽/行高由调用方给定，便于普通 / 放大两种尺寸复用） */
@Composable
private fun PeriodGrid(
    selected: Set<Pair<Int, Int>>, th: AppColors, onChange: (Set<Pair<Int, Int>>) -> Unit,
    cellW: androidx.compose.ui.unit.Dp, cellH: androidx.compose.ui.unit.Dp
) {
    // pointerInput(Unit) 不会因选中集变化重启，用这两个 holder 读最新的选中集与回调
    val latestSelected = rememberUpdatedState(selected)
    val latestOnChange = rememberUpdatedState(onChange)
    Column(Modifier.fillMaxWidth()) {
        Row {
            Box(Modifier.width(18.dp)) {}
            for (d in 1..7) Text(
                dayNameShort(d), fontSize = 10.sp, color = th.textSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.width(cellW)
            )
        }
        Row {
            Column {
                for (p in 1..11) Box(
                    Modifier.width(18.dp).height(cellH), contentAlignment = Alignment.Center
                ) { Text("$p", fontSize = 9.sp, color = th.textSecondary) }
            }
            Box(
                // 宽度必须是 cellW*7 的精确值：手势按 size.width/7 划分格子，
                // 若用 weight(1f) 拉伸，画出来的格子（cellW 间距）和手势命中区（宽/7 间距）会错位
                Modifier.width(cellW * 7).height(cellH * 11).clip(RoundedCornerShape(8.dp))
                    .background(th.divider.copy(alpha = 0.35f))
                    .testTag("periodGrid")
                    .pointerInput(Unit) {
                        val w = size.width / 7f; val h = size.height / 11f
                        fun cell(x: Float, y: Float): Pair<Int, Int> =
                            ((x / w).toInt().coerceIn(0, 6) + 1) to ((y / h).toInt().coerceIn(0, 10) + 1)
                        fun paint(base: Set<Pair<Int, Int>>, c: Pair<Int, Int>, add: Boolean): Set<Pair<Int, Int>> =
                            if (add) base + c else base - c
                        // 关键：pointerInput 以 Unit 为 key，手势不会因 selected 变化而重启（旧实现每次
                        // onChange 都会重启检测、把正在进行的拖拽掐断，所以最多只画到第一格）。
                        // 因此这里改为每次手势开始时从 latestSelected / latestOnChange 读最新值。
                        //
                        // 手势判定：先用 touchSlop 区分"点击"与"拖拽"，避免误触；若父级滚动（弹窗是
                        // verticalScroll）先消费了事件，就放弃本次绘制、把滚动让给父级。
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startCell = cell(down.position.x, down.position.y)
                            val add = startCell !in latestSelected.value
                            val slop = viewConfiguration.touchSlop
                            val downPos = down.position
                            var dragging = false
                            var cancelled = false
                            var painted = latestSelected.value
                            var lastCell = startCell
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) {
                                    // 抬起：没越过 slop 且父级没消费 => 单击，切换该格
                                    if (!dragging && !cancelled) {
                                        latestOnChange.value(paint(painted, startCell, add))
                                    }
                                    break
                                }
                                if (cancelled) { ch.consume(); continue }
                                if (!dragging) {
                                    val dx = ch.position.x - downPos.x
                                    val dy = ch.position.y - downPos.y
                                    if (dx * dx + dy * dy < slop * slop) {
                                        // 还在 slop 内：若父级已开始处理（如纵向滚动），放弃，避免误画
                                        if (ch.isConsumed) { cancelled = true; ch.consume() }
                                        continue
                                    }
                                    dragging = true
                                    // 越界：此刻才提交起点 + 起点所在的模式（选中/擦除）
                                    painted = paint(painted, startCell, add)
                                    latestOnChange.value(painted)
                                    lastCell = startCell
                                }
                                val c = cell(ch.position.x, ch.position.y)
                                if (c != lastCell) {
                                    lastCell = c
                                    val next = paint(painted, c, add)
                                    if (next != painted) { painted = next; latestOnChange.value(painted) }
                                }
                                ch.consume()
                            }
                        }
                    }
            ) {
                for ((d, p) in selected) {
                    Box(
                        Modifier.offset(x = cellW * (d - 1), y = cellH * (p - 1))
                            .width(cellW).height(cellH).padding(1.dp)
                            .background(th.accent.copy(alpha = 0.45f), RoundedCornerShape(3.dp))
                    )
                }
            }
        }
    }
}

/** 把选中的格子按星期归并成若干时段 (day, start, end) */
fun slotsToRuns(slots: Set<Pair<Int, Int>>): List<Triple<Int, Int, Int>> =
    slots.groupBy { it.first }.toSortedMap().map { (d, list) ->
        val ps = list.map { it.second }
        Triple(d, ps.min(), ps.max())
    }

/** 编辑课程：改 名称/老师/教室/时段(可多选)/周次，范围可勾选"整个学期 / 仅本周"（默认都不勾=整学期） */
@Composable
fun EditCourseDialog(
    course: Course,
    currentWeek: Int,
    th: AppColors,
    sameNameCourses: List<Course> = listOf(course),
    onDismiss: () -> Unit,
    onConfirm: (name: String, teacher: String, location: String, credit: String, slots: List<Triple<Int, Int, Int>>, weeks: List<Int>, onlyThisWeek: Boolean, syncSameName: Boolean) -> Unit
) {
    val sameNameCount = sameNameCourses.size
    var name by remember { mutableStateOf(course.name) }
    var teacher by remember { mutableStateOf(course.teacher) }
    var location by remember { mutableStateOf(course.location) }
    // 学分在这里改（详情页只读）：清空保存 = 清掉学分
    var credit by remember { mutableStateOf(course.credit ?: "") }
    var slots by remember {
        mutableStateOf(
            if (course.day == 0) emptySet()
            else (course.startPeriod..course.endPeriod).map { course.day to it }.toSet()
        )
    }
    var weeksText by remember { mutableStateOf(weeksToText(course.weeks)) }
    var wholeTerm by remember { mutableStateOf(false) }
    var thisWeekOnly by remember { mutableStateOf(false) }
    var syncSameName by remember { mutableStateOf(sameNameCount > 1) }
    // 时段全部清空 = 按所选范围删除这门课（普通课）；整周课清空=保持整周，不算删除
    val deletingByClearing = course.day != 0 && slots.isEmpty()
    val valid = name.isNotBlank()

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DialogHeader(th, "编辑课程", "✏️")
            Spacer(Modifier.height(10.dp))
            SettingField(th, "📚", name, { name = it }, "课程名", padded = false)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingField(th, "👨🏫", teacher, { teacher = it }, "老师", padded = false, modifier = Modifier.weight(1f))
                SettingField(th, "📍", location, { location = it }, "教室", padded = false, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            SettingField(th, "🎓", credit, { credit = it }, "学分（教务没抓到可自己填）", padded = false,
                modifier = Modifier.testTag("editCreditField"))
            Spacer(Modifier.height(12.dp))
            // 整周安排（实习/实验/课程设计）也能设具体时间：留空=保持整周（第 12 行横跨周一~周五）；
            // 选了具体时段就变成普通课、移到上面的网格里（Repository.editCourse 已按此处理）
            Text(
                if (course.day != 0) "上课时间（点选 / 拖拽，可多选组合）"
                else "上课时间（整周安排可留空；选了具体时段就变成普通课）",
                fontSize = 12.sp, color = th.textSecondary
            )
            Spacer(Modifier.height(4.dp))
            PeriodPicker(slots, th) { slots = it }
            when {
                course.day == 0 && slots.isEmpty() -> {
                    Spacer(Modifier.height(4.dp))
                    Text("当前：整周安排（不占具体时段）", fontSize = 11.sp, color = th.textSecondary)
                }
                deletingByClearing -> {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "时段已全部清空：保存后这门课会按所选范围删除（" +
                            if (thisWeekOnly) "只删第 $currentWeek 周" else "整个学期都删" + "）。",
                        fontSize = 11.sp, lineHeight = 15.sp, color = dangerRed(th)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { wholeTerm = !wholeTerm }
                        .padding(end = 6.dp)
                ) {
                    Checkbox(checked = wholeTerm, onCheckedChange = { wholeTerm = it })
                    Text("整个学期", fontSize = 13.sp, color = th.textPrimary)
                }
                Spacer(Modifier.width(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { thisWeekOnly = !thisWeekOnly }
                ) {
                    Checkbox(checked = thisWeekOnly, onCheckedChange = { thisWeekOnly = it })
                    Text("仅第 $currentWeek 周", fontSize = 13.sp, color = th.textPrimary)
                }
            }
            Spacer(Modifier.height(8.dp))
            if (!thisWeekOnly) {
                SettingField(th, "🗓️", weeksText, { weeksText = it }, "周次（如 1-16,18）", padded = false)
            } else {
                Text("只改第 $currentWeek 周，其余周次不变。", fontSize = 11.sp, color = th.textSecondary)
            }
            if (sameNameCount > 1) {
                Spacer(Modifier.height(10.dp))
                // 同名课程同步修改：默认勾选。勾上后，改名称/老师/教室/时段会同步到本周所有同名课；
                // 时段选择器预填"整门课"的时段（所有同名课的并集），方便一起调整。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { syncSameName = !syncSameName }
                        .testTag("editSyncRow")
                ) {
                    Checkbox(checked = syncSameName, onCheckedChange = { syncSameName = it })
                    Text("同步修改本周所有「${course.name}」课（共 $sameNameCount 节）", fontSize = 13.sp, color = th.textPrimary)
                }
                if (syncSameName) {
                    Text(
                        "本周这几节会一起改（名称/老师/教室/时段）。取消勾选则只改这一节。",
                        fontSize = 11.sp, color = th.textSecondary
                    )
                }
            }
            // 勾选"同步"时把时段选择器预填成本周整门课的并集；取消勾选要还原成这一节自己的时段
            //（否则带着并集保存"只改这一节"，会把这一节拆成覆盖并集的多条课 → 重复）
            LaunchedEffect(syncSameName) {
                if (course.day != 0) {
                    slots = if (syncSameName) {
                        val u = unionSlots(sameNameCourses)
                        if (u.isNotEmpty()) u else slots
                    } else {
                        (course.startPeriod..course.endPeriod).map { course.day to it }.toSet()
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("取消", color = th.textSecondary) }
                Spacer(Modifier.width(6.dp))
                Button(shape = RoundedCornerShape(12.dp), enabled = valid, onClick = {
                    onConfirm(
                        name, teacher, location, credit.trim(), slotsToRuns(slots),
                        if (thisWeekOnly) listOf(currentWeek) else parseWeekNumbers(weeksText),
                        thisWeekOnly, syncSameName && sameNameCount > 1
                    )
                }, modifier = Modifier.testTag("editSaveButton")) { Text("保存") }
            }
        }
    }
}

/**
 * 删除课程确认框：范围可选【整个学期 / 仅第 N 周】，与编辑弹窗同款分段选择器 + 勾选行。
 * 整学期删除会记住位置：重新抓取/自动更新也不会把这门课导回来；
 * 想恢复就在手动导入时选「用教务的」（重置），或重新手动添加。
 */
@Composable
fun DeleteCourseDialog(
    course: Course,
    currentWeek: Int,
    th: AppColors,
    sameNameCourses: List<Course> = listOf(course),
    onDismiss: () -> Unit,
    onConfirm: (onlyThisWeek: Boolean, syncSameName: Boolean) -> Unit
) {
    val sameNameCount = sameNameCourses.size
    // 这门课不在当前周的课表里（如"显示非本周课程"的半透明课）时，"仅第 N 周"删了等于没删，
    // 只提供整学期删除，不给无效选项
    val canThisWeek = course.weeks.isEmpty() || currentWeek in course.weeks
    var wholeTerm by remember { mutableStateOf(true) }
    var syncSameName by remember { mutableStateOf(sameNameCount > 1) }

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DialogHeader(th, "删除课程", "🗑️")
            Spacer(Modifier.height(10.dp))
            Text(
                "「${course.name}」", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                color = th.textPrimary
            )
            val sub = listOfNotNull(
                if (course.day == 0) "整周安排" else "${dayName(course.day)} 第${course.startPeriod}-${course.endPeriod}节",
                course.location.ifEmpty { null },
                course.teacher.ifEmpty { null },
                course.credit?.takeIf { it.isNotEmpty() }?.let { "学分 $it" }
            ).joinToString(" · ")
            if (sub.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(sub, fontSize = 11.sp, color = th.textSecondary)
            }
            Spacer(Modifier.height(12.dp))
            if (canThisWeek) {
                Text("删除范围", fontSize = 12.sp, color = th.textSecondary)
                Spacer(Modifier.height(4.dp))
                SegmentedControl(
                    th, listOf("整个学期", "仅第 $currentWeek 周"),
                    if (wholeTerm) 0 else 1, { wholeTerm = it == 0 },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    if (wholeTerm)
                        "所有周的这门课都会移除；重新抓取或自动更新也不会再导入它。"
                    else
                        "只把这门课从第 $currentWeek 周的课表里去掉，其他周不受影响。",
                    fontSize = 11.sp, lineHeight = 15.sp, color = th.textSecondary
                )
            } else {
                Text(
                    "这门课不在第 $currentWeek 周的课表里，只能整学期删除。",
                    fontSize = 11.sp, lineHeight = 15.sp, color = th.textSecondary
                )
            }
            if (sameNameCount > 1) {
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { syncSameName = !syncSameName }
                ) {
                    Checkbox(checked = syncSameName, onCheckedChange = { syncSameName = it })
                    Text(
                        "本周所有「${course.name}」课一起删（共 $sameNameCount 节）",
                        fontSize = 13.sp, color = th.textPrimary
                    )
                }
                if (syncSameName) {
                    Text(
                        "本周这几节会一起删除。取消勾选则只删这一节。",
                        fontSize = 11.sp, color = th.textSecondary
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("取消", color = th.textSecondary) }
                Spacer(Modifier.width(6.dp))
                Button(
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = dangerRed(th)),
                    modifier = Modifier.testTag("confirmDeleteButton"),
                    onClick = { onConfirm(!wholeTerm && canThisWeek, syncSameName && sameNameCount > 1) }
                ) { Text("删除") }
            }
        }
    }
}

/** 某教学周 7 天的日期，按【显示顺序】返回（与课表列顺序一致）：
 *  周一起点 = 周一..周日；周日起点 = 周日..周六（该周周日即本周第一天，不是下个周日）。
 *  解析失败返回 null 列表。
 *
 *  修复：旧实现恒返回「周一..周日」，切周日起点时靠旋转数组（把结尾的周日挪到第一列）——
 *  结果周日列显示的是【本周之后的那个周日】，与日期条高亮的【本周之前的周日】差了整整一周 → 错位。 */
fun weekDates(startMonday: String, week: Int, startSunday: Boolean = false): List<LocalDate?> = try {
    val s = LocalDate.parse(startMonday, DATE_FMT)
    val monday = s.plusDays(((week - 1) * 7).toLong())
    val first = if (startSunday) monday.minusDays(1) else monday
    (0..6).map { first.plusDays(it.toLong()) }
} catch (e: Exception) {
    List(7) { null }
}

/** 当前时间正处在第几节（今天高亮左列用）；不在任何一节课内返回 -1。整列只算一次 */
fun nowPeriodIndex(campus: String): Int {
    val times = CampusTimes.times(campus)
    val now = try {
        LocalTime.now()
    } catch (e: Exception) {
        return -1
    }
    for (p in 1..11) {
        val t = times[p] ?: continue
        try {
            if (!now.isBefore(LocalTime.parse(t.first)) && now.isBefore(LocalTime.parse(t.second))) return p
        } catch (e: Exception) {
        }
    }
    return -1
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsDialog(
    schedule: Schedule,
    th: AppColors,
    onDone: () -> Unit,
    onShowTutorial: () -> Unit = {},
    partner: PartnerSchedule? = null,
    coupleOn: Boolean = false,
    onOpenCouple: () -> Unit = {},
    onToggleCouple: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    var user by remember { mutableStateOf(Repository.user) }
    var pass by remember { mutableStateOf("") }
    var savePass by remember { mutableStateOf(Repository.savedPass) }
    var auto by remember { mutableStateOf(Repository.autoUpdate) }
    var url by remember { mutableStateOf(Repository.jwUrl) }
    var start by remember { mutableStateOf(schedule.termStartMonday) }
    var weekOverride by remember {
        mutableStateOf(Repository.weekOverride.takeIf { it > 0 }?.toString() ?: "")
    }
    var mode by remember { mutableStateOf(Repository.themeMode) }
    var paletteId by remember { mutableStateOf(Repository.paletteId) }
    var customHue by remember { mutableStateOf(Repository.customHue) }
    var invert by remember { mutableStateOf(Repository.invert) }
    var startSunday by remember { mutableStateOf(Repository.weekStartSunday) }
    var checkUp by remember { mutableStateOf(Repository.checkUpdate) }
    var showOther by remember { mutableStateOf(Repository.showOtherWeekCourses) }
    var bgUri by remember { mutableStateOf(Repository.backgroundImageUri) }
    var bgDim by remember { mutableStateOf(Repository.backgroundDim) }
    // 更新公告（设置里手动查看）
    val annScope = rememberCoroutineScope()
    var annLoading by remember { mutableStateOf(false) }
    var annInfo by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    // 选图器：系统图片选择器（无需存储权限，返回可读 content:// URI）
    val bgPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            bgUri = uri.toString()
        }
    }

    // 导出 Excel：用户选保存位置后，把课表表格数据原样导出成 .xlsx（网格表 + 全字段课程清单）
    val exportScope = rememberCoroutineScope()
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        )
    ) { uri ->
        if (uri != null) {
            exportScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val s = Repository.loadSchedule()
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(ExcelExport.buildWorkbook(s, s.campus))
                        } ?: return@runCatching false
                        true
                    }.getOrDefault(false)
                }
                Toast.makeText(
                    context,
                    if (ok) "已导出 Excel（含课程表 + 课程清单两张表）" else "导出失败，请重试",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    val icsExportLauncher = textExportLauncher(exportScope, context, "text/calendar") {
        val s = Repository.loadSchedule()
        IcsExport.buildIcs(s, s.campus)
    }

    /** 生成 Excel 并直接分享：写 cache/exports/ 下的 .xlsx → ACTION_SEND → 系统面板 */
    fun shareExcelNow() {
        exportScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val s = Repository.loadSchedule()
                    val name = ExcelExport.suggestedFileName(s)
                    ShareUtil.writeBinaryFile(context, name, ExcelExport.buildWorkbook(s, s.campus)) to name
                }.getOrNull()
            }
            if (res == null) {
                Toast.makeText(context, "生成 Excel 失败，请重试", Toast.LENGTH_LONG).show()
                return@launch
            }
            ShareUtil.shareFile(
                context, res.first,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                subject = res.second,
                text = "南林课程表（Excel，含课程表 + 课程清单两张表）",
                chooserTitle = "发送课程表到"
            )
        }
    }

    MacDialog(color = th.surface, onDismissRequest = onDone) { close ->
        Column {
            // 内层滚动列只放表单内容，取消/保存按钮固定在卡片底部
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("设置", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = th.textPrimary)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "v${MainActivity.currentVersionName(context)}",
                        fontSize = 11.sp, color = th.textSecondary
                    )
                }

                SectionTitle("账号与导入", th.accent, "👤")
                SettingsCard(th) {
                    SettingField(th, "🆔", user, { user = it }, "学号 / 账号")
                    SettingsDivider(th)
                    SettingField(th, "🔑", pass, { pass = it },
                        if (savePass) "密码（已保存，留空不改）" else "密码")
                    SettingsDivider(th)
                    SettingField(th, "🔗", url, { url = it }, "教务网址（默认课表页，可改）")
                    SettingsDivider(th)
                    SettingsSwitchRow(th, "💾", SETTING_TINTS[0], "保存密码", savePass, { savePass = it },
                        subtitle = "仅存本机，不上传")
                    SettingsDivider(th)
                    SettingsSwitchRow(th, "🔄", SETTING_TINTS[2], "打开时自动更新", auto, { auto = it },
                        subtitle = "每次启动同步教务最新课表")
                }

                SectionTitle("一周起点", th.accent, "📅")
                SettingsCard(th) {
                    SettingsRow(th, "📅", SETTING_TINTS[3], "每周从哪天开始") {
                        SegmentedControl(
                            th, listOf("周一", "周日"),
                            if (startSunday) 1 else 0,
                            { startSunday = it == 1 },
                            modifier = Modifier.width(140.dp)
                        )
                    }
                }

                SectionTitle("色系", th.accent, "🎨")
                SettingsCard(th) {
                    PaletteSwatchRow(
                        th, PALETTES, PALETTE_NAMES,
                        selectedIndex = if (customHue in 0..359) -1 else paletteId,
                        onSelect = { paletteId = it; customHue = -1 },
                        onCustom = { if (customHue < 0) customHue = 210 }
                    )
                    if (customHue in 0..359) {
                        SettingsDivider(th)
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("色相", fontSize = 12.sp, color = th.textSecondary)
                            Spacer(Modifier.width(8.dp))
                            Slider(
                                value = customHue.toFloat(),
                                onValueChange = { customHue = it.toInt() },
                                valueRange = 0f..359f,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(10.dp))
                            Box(
                                Modifier
                                    .size(24.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(Color.hsl(customHue.toFloat(), 0.55f, 0.5f))
                            )
                        }
                    }
                }

                SectionTitle("外观", th.accent, "🌗")
                SettingsCard(th) {
                    SettingsRow(th, "🌗", SETTING_TINTS[4], "主题模式") {
                        SegmentedControl(
                            th, listOf("系统", "浅色", "深色"),
                            when (mode) { "light" -> 1; "dark" -> 2; else -> 0 },
                            { mode = listOf("auto", "light", "dark")[it] },
                            modifier = Modifier.width(168.dp)
                        )
                    }
                    SettingsDivider(th)
                    SettingsSwitchRow(th, "🌓", SETTING_TINTS[4], "反色", invert, { invert = it },
                        subtitle = "在当前模式上翻转明暗")
                    SettingsDivider(th)
                    SettingsSwitchRow(th, "👀", SETTING_TINTS[1], "显示非本周课程", showOther, { showOther = it },
                        subtitle = "其他周的课半透明显示")
                }

                SectionTitle("情侣课表", th.accent, "❤️")
                SettingsCard(th) {
                    SettingsRow(
                        th, "💌", PARTNER_TINT,
                        if (partner != null) "已绑定：${partner.name}" else "绑定 TA 的课表",
                        subtitle = if (partner != null)
                            "${partner.courses.size} 门课 · 点此查看/更新/解除绑定"
                        else
                            "交换情侣码，在同一张课表里看到彼此的课",
                        onClick = onOpenCouple
                    ) { SettingsChevron(th) }
                    if (partner != null) {
                        SettingsDivider(th)
                        SettingsSwitchRow(
                            th, "👀", PARTNER_TINT, "在课表中显示 TA 的课",
                            coupleOn, onToggleCouple,
                            subtitle = "粉色卡片 = TA 的课；同时段时上下显示"
                        )
                    }
                }

                SectionTitle("背景图片", th.accent, "🖼️")
                SettingsCard(th) {
                    SettingsRow(
                        th, "🖼️", SETTING_TINTS[5], "自定义背景",
                        subtitle = "上传一张自己的图片做课表背景（仅存本机，不上传）"
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = {
                                    bgPicker.launch(
                                        androidx.activity.result.PickVisualMediaRequest(
                                            ActivityResultContracts.PickVisualMedia.ImageOnly
                                        )
                                    )
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text(if (bgUri.isEmpty()) "上传" else "更换", fontSize = 12.sp) }
                            if (bgUri.isNotEmpty()) {
                                Spacer(Modifier.width(6.dp))
                                TextButton(
                                    onClick = { bgUri = "" },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) { Text("清除", fontSize = 12.sp, color = th.textSecondary) }
                            }
                        }
                    }
                    if (bgUri.isNotEmpty()) {
                        SettingsDivider(th)
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("清晰度", fontSize = 12.sp, color = th.textSecondary)
                            Spacer(Modifier.width(8.dp))
                            Slider(
                                value = bgDim.toFloat(),
                                onValueChange = { bgDim = it.toInt() },
                                valueRange = 0f..100f,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("$bgDim%", fontSize = 12.sp, color = th.textSecondary)
                        }
                    }
                }

                SectionTitle("更新", th.accent, "🔄")
                SettingsCard(th) {
                    SettingsSwitchRow(th, "🔔", SETTING_TINTS[2], "自动检查新版本", checkUp, { checkUp = it },
                        subtitle = "打开时后台访问 GitHub")
                    SettingsDivider(th)
                    // 手动检查：到 GitHub 搜索最新 Release，有新版直接给下载入口
                    var checking by remember { mutableStateOf(false) }
                    var checkResult by remember { mutableStateOf<List<String>?>(null) } // [版本, 链接] 或 ["LATEST"] 或 ["FAIL"]
                    val scope = rememberCoroutineScope()
                    SettingsRow(
                        th, "⬇️", SETTING_TINTS[0], "立即检查更新",
                        subtitle = when (checkResult?.firstOrNull()) {
                            "LATEST" -> "✓ 已是最新版本 v${MainActivity.currentVersionName(context)}"
                            "FAIL" -> "检查失败（连不上 GitHub，稍后再试）"
                            null -> null
                            else -> "⬇️ 发现新版本 v${checkResult!![0]}，点此下载"
                        },
                        onClick = {
                            if (checking) return@SettingsRow
                            checking = true
                            checkResult = null
                            scope.launch {
                                val remote = withContext(Dispatchers.IO) { MainActivity.fetchLatestRelease() }
                                checking = false
                                checkResult = when {
                                    remote == null -> listOf("FAIL")
                                    MainActivity.isNewerVersion(
                                        remote.first, MainActivity.currentVersionName(context)
                                    ) -> listOf(remote.first, remote.second)
                                    else -> listOf("LATEST")
                                }
                                // 发现新版：直接跳到下载
                                if (checkResult?.size == 2) openUrl(context, checkResult!![1])
                            }
                        }
                    ) {
                        if (checking) {
                            Text("检查中…", fontSize = 12.sp, color = th.textSecondary)
                        } else {
                            SettingsChevron(th)
                        }
                    }
                }

                SectionTitle("学期", th.accent, "🗓️")
                SettingsCard(th) {
                    SettingsRow(
                        th, "📆", SETTING_TINTS[3], "第一周周一", subtitle = start,
                        onClick = {
                            val cal = Calendar.getInstance()
                            DatePickerDialog(context, { _, y, m, d ->
                                start = "%04d-%02d-%02d".format(y, m + 1, d)
                            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH),
                                cal.get(Calendar.DAY_OF_MONTH)).show()
                        }
                    ) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingField(
                        th, "🔢", weekOverride,
                        { weekOverride = it.filter { ch -> ch.isDigit() }.take(2) },
                        "手动指定当前周（留空 = 自动）",
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    )
                }

                SectionTitle("导出", th.accent, "📤")
                SettingsCard(th) {
                    SettingsRow(
                        th, "📤", SETTING_TINTS[5], "导出 Excel 课表",
                        subtitle = "横轴星期、纵轴节次的课程表 + 一门课一行的课程清单（老师/教室/节次/周次/学分/备忘录都在；教务没给的显示「——」，可在 Excel 里自己补）",
                        onClick = {
                            exportLauncher.launch(ExcelExport.suggestedFileName(Repository.loadSchedule()))
                        }
                    ) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingsRow(
                        th, "📤", SETTING_TINTS[3], "分享课表 Excel 给好友",
                        subtitle = "生成 .xlsx 后立刻弹出分享面板，直接选 QQ / 微信 / 邮件发给同学，不用自己挑保存位置",
                        onClick = { shareExcelNow() }
                    ) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingsRow(
                        th, "📆", SETTING_TINTS[2], "导出日历 ICS",
                        subtitle = "按周次和三校区作息展开成日历事件，导入系统日历后自动按周显示上课时间（整周实习无具体时刻，不含）",
                        onClick = {
                            icsExportLauncher.launch(IcsExport.suggestedFileName(Repository.loadSchedule()))
                        }
                    ) { SettingsChevron(th) }
                }

                SectionTitle("关于", th.accent, "ℹ️")
                SettingsCard(th) {
                    // 更新公告：拉最新 Release 的公告正文（与自动弹窗共用一套内容）
                    SettingsRow(th, "📢", SETTING_TINTS[1], "更新公告",
                        subtitle = if (annLoading) "获取中…" else "看看最新版本更新了什么",
                        onClick = {
                            if (annLoading) return@SettingsRow
                            annLoading = true
                            annScope.launch {
                                val remote = withContext(Dispatchers.IO) { MainActivity.fetchLatestRelease() }
                                annLoading = false
                                if (remote == null) {
                                    Toast.makeText(context, "获取失败（连不上 GitHub，稍后再试）", Toast.LENGTH_SHORT).show()
                                } else {
                                    annInfo = remote
                                }
                            }
                        }
                    ) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingsRow(th, "📖", SETTING_TINTS[4], "使用教程",
                        subtitle = "看看怎么用、怎么自动更新",
                        onClick = { onShowTutorial() }) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingsRow(th, "🐙", SETTING_TINTS[0], "GitHub",
                        subtitle = "github.com/${MainActivity.GITHUB_USER}",
                        onClick = { openUrl(context, MainActivity.GITHUB_URL) }) { SettingsChevron(th) }
                    SettingsDivider(th)
                    SettingsRow(th, "📦", SETTING_TINTS[5], "版本",
                        subtitle = "南林课程表 v${MainActivity.currentVersionName(context)}")
                }

            }

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("取消", color = th.textSecondary) }
                Spacer(Modifier.width(4.dp))
                Button(onClick = {
                    Repository.user = user
                    if (pass.isNotEmpty()) {
                        Repository.pass = pass
                        Repository.savedPass = savePass
                    } else {
                        Repository.savedPass = savePass
                    }
                    Repository.autoUpdate = auto
                    Repository.jwUrl = url.trim()
                    Repository.weekOverride = weekOverride.toIntOrNull()?.takeIf { it in 1..53 } ?: 0
                    Repository.saveSchedule(schedule.copy(termStartMonday = start))
                    Repository.themeMode = mode
                    Repository.paletteId = paletteId
                    Repository.customHue = customHue
                    Repository.invert = invert
                    Repository.weekStartSunday = startSunday
                    Repository.checkUpdate = checkUp
                    Repository.showOtherWeekCourses = showOther
                    Repository.backgroundImageUri = bgUri
                    Repository.backgroundDim = bgDim
                    Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show()
                    close()
                }) { Text("保存") }
            }

            // 设置里手动查看的更新公告（盖在设置弹窗上层）
            annInfo?.let { (v, url, body) ->
                AnnouncementDialog(version = v, body = body, url = url, th = th, onDone = { annInfo = null })
            }

        }
    }
}

/**
 * 文本类导出（日历 ICS）用的 CreateDocument 启动器：
 * 用户选好保存位置后，在 IO 线程生成文本并写 UTF-8 字节，完成后 Toast。
 */@Composable
private fun textExportLauncher(
    scope: CoroutineScope,
    context: android.content.Context,
    mime: String,
    build: () -> String
): ManagedActivityResultLauncher<String, Uri?> =
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(build().toByteArray(Charsets.UTF_8))
                        } ?: return@runCatching false
                        true
                    }.getOrDefault(false)
                }
                Toast.makeText(context, if (ok) "已导出" else "导出失败，请重试", Toast.LENGTH_LONG).show()
            }
        }
    }

/** 详情弹窗的信息行：图标 + 标签 + 值 */@Composable
fun InfoRow(icon: String, label: String, value: String, th: AppColors) {
    if (value.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(icon, fontSize = 13.sp)
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 11.sp, color = th.textSecondary, modifier = Modifier.width(38.dp))
        Text(
            value, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = th.textPrimary,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * 详情弹窗的节次行：同名课在本周的其他上课时间逐行列出，
 * 当前这节前面加圆点、加粗（如一节课周三周五都上 → 两行）。
 */
@Composable
fun PeriodRows(sel: Course, sameName: List<Course>, campus: String, th: AppColors) {
    val times = CampusTimes.times(campus)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text("⏰", fontSize = 13.sp)
        Spacer(Modifier.width(8.dp))
        Text(
            "节次", fontSize = 11.sp, color = th.textSecondary,
            modifier = Modifier.width(38.dp).padding(top = 2.dp)
        )
        Column(Modifier.weight(1f)) {
            sameName.forEach { x ->
                val t1 = x.startTime.ifEmpty { times[x.startPeriod]?.first ?: "" }
                val t2 = x.endTime.ifEmpty { times[x.endPeriod]?.second ?: "" }
                val span = if (x.startPeriod == x.endPeriod) "第${x.startPeriod}节"
                else "第${x.startPeriod}-${x.endPeriod}节"
                val isCurrent = x.id == sel.id && sameName.size > 1
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isCurrent) {
                        Box(
                            Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(th.accent)
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        "${dayName(x.day)} $span" +
                                if (t1.isNotEmpty() && t2.isNotEmpty()) " · $t1-$t2" else "",
                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                        color = th.textPrimary
                    )
                }
            }
        }
    }
}

/** 首次打开的使用教程：顶部 GitHub 链接，底部固定「不再显示」勾选 +「关闭」按钮 */
@Composable
fun TutorialDialog(th: AppColors, onDone: () -> Unit) {
    val context = LocalContext.current
    var dontShow by remember { mutableStateOf(false) }
    MacDialog(color = th.surface, onDismissRequest = {
        if (dontShow) Repository.showTutorial = false
        onDone()
    }) { close ->
        Column(Modifier.fillMaxWidth()) {
            DialogHeader(th, "使用教程", "📖")
            Spacer(Modifier.height(2.dp))
            Text(
                "GitHub：github.com/${MainActivity.GITHUB_USER}",
                fontSize = 12.sp, fontWeight = FontWeight.Medium, color = th.accent,
                modifier = Modifier
                    .clickable { openUrl(context, MainActivity.GITHUB_URL) }
                    .padding(vertical = 2.dp)
            )
            Spacer(Modifier.height(8.dp))
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                listOf(
                    "👆 单击课程格" to "选中高亮，看清这节课的时间地点。",
                    "👆👆 双击课程格" to "打开详情：查看完整信息、写备忘录（格子右上角会显示 📝）、填学分；同一门课一周上多次时会一并列出。",
                    "➕ 点空白格" to "手动添加课程，可选 每周 / 单周 / 双周 / 仅本周。",
                    "↔️ 左右滑动" to "切换上一周 / 下一周；顶部日期条也能拖动，点某一天直接跳到那一周。",
                    "🔝 顶栏按钮" to "从左到右：课表/列表视图切换、切换校区、手动更新课表、情侣课表、设置。",
                    "💞 情侣课表" to "点顶栏爱心：把自己的课表变成「情侣码」发给 TA，再导入 TA 的情侣码，两张课表就叠在一起。粉色卡片是 TA 的课（点开只读，不会误改）；与自己的课同时段时上下显示。再点一下爱心可随时收起。",
                    "🎨 设置" to "6 套色系 + 自定义色相、深色模式、反色、一周起点、学期第一周日期；设置底部可随时重新打开本教程。",
                    "🔄 自动更新" to "在设置里保存账号密码后，打开 App 会自动同步教务最新课表；同步失败不影响已保存的课表。手动加的课会被教务数据覆盖。",
                    "⬇️ 检查更新" to "打开 App 时后台访问 GitHub 检查新版本（设置里可关闭，也可随时手动检查），发现新版点顶部横条或设置里的下载入口即可。"
                ).forEachIndexed { i, (title, desc) ->
                    if (i > 0) Spacer(Modifier.height(9.dp))
                    Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = th.textPrimary)
                    Text(
                        desc, fontSize = 12.sp, lineHeight = 17.sp,
                        color = th.textSecondary,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
            HorizontalDivider(color = th.divider, thickness = 1.dp)
            Spacer(Modifier.height(4.dp))
            // 底部固定行：不再显示 + 关闭（内容滚动，这行不动）
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { dontShow = !dontShow }
                ) {
                    Checkbox(checked = dontShow, onCheckedChange = { dontShow = it })
                    Text("不再显示", fontSize = 13.sp, color = th.textPrimary)
                }
                Button(onClick = close) { Text("关闭") }
            }
        }
    }
}

/** 用系统浏览器打开链接；没有浏览器等异常时静默忽略 */
fun openUrl(ctx: android.content.Context, url: String) {
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: Exception) {}
}


/** 计算当前教学周：优先手动指定（1..53 之外视为没填，防手滑填出"第 99 周"），否则按第一周周一推算 */
fun resolveCurrentWeek(startMonday: String): Int {
    if (Repository.weekOverride in 1..53) return Repository.weekOverride
    return try {
        val start = LocalDate.parse(startMonday, DATE_FMT)
        val diff = ChronoUnit.DAYS.between(start, LocalDate.now())
        if (diff < 0) 1 else (diff / 7 + 1).toInt()
    } catch (e: Exception) {
        1
    }
}


/** 课程卡片颜色：有自定义色相优先，否则跟随色系（顶层函数，各 composable 共用） */
fun courseCardColor(name: String, th: AppColors): Pair<Color, Color> {
    val hue = Repository.courseColorHue(name)
    if (hue >= 0) return cardColorFromHue(hue.toFloat(), th.dark)
    return th.cardColor(name)
}
