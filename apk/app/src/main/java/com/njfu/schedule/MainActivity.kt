package com.njfu.schedule

import android.annotation.SuppressLint
import android.app.Activity
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import android.app.DatePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.temporal.ChronoUnit
import java.util.Calendar

val colorTickSignal = mutableIntStateOf(0)

/** 投票后递增：让课程详情里的投票入口行重新拉摘要（投票完返回要看到最新数字） */
val voteTick = mutableIntStateOf(0)

class MainActivity : ComponentActivity() {

    private val refreshSignal = mutableStateOf(0)
    private var bgJob: Job? = null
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
        bgJob = lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) {
                try {
                    val result = HttpGrabber.grab(
                        Repository.user, Repository.pass, Repository.loadSchedule().term,
                        Repository.httpCookies
                    ) { status -> Log.d(TAG, "HTTP抓取: $status") }
                    val parsed = JwxtParser.parseHtml(result.tableHtml)?.takeIf { it.courses.isNotEmpty() }
                        ?: return@withContext null
                    val credits = result.creditHtml?.let {
                        runCatching { JwxtParser.parseCredits(it) }.getOrDefault(emptyMap())
                    }.orEmpty()
                    Triple(parsed, credits, result.cookies)
                } catch (e: Exception) {
                    Log.d(TAG, "HTTP抓取失败，回退 WebView: ${e.message}")
                    null
                }
            }
            if (update == null) {
                runBackgroundUpdateWebView()
            } else {
                val (parsed, credits, cookies) = update
                Repository.httpCookies = cookies
                Repository.replaceCourses(parsed.courses, parsed.term, keepEdited = true)
                Repository.applyCredits(credits)
                refreshSignal.value++
            }
        }
    }

    internal fun stopBackgroundUpdate() {
        bgJob?.cancel()
        destroyBgWebView()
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
                    if (bgWebView !== wv) return
                    val cookies = CookieManager.getInstance()
                    lifecycleScope.launch(Dispatchers.IO) { cookies.flush() }
                    // 登录页的验证码框/节流检查是异步的，分批多试几次自动登录；
                    // 统一认证手机版模板会常驻渲染验证码输入框（未必真的要求填写），
                    // 所以不因它存在而跳过——若真需要验证码，提交失败无害，用户手动接管。
                    for (d in longArrayOf(300, 3000, 8000)) {
                        wv.postDelayed({ if (bgWebView === wv) autoLoginOnce(wv) }, d)
                    }
                    // 登录跳转+课表渲染耗时不确定，分批多试几次抓取。
                    // 会话有效时页面 1~2s 内就渲染完，首抓提前到 1.8s（原来白等 4s）；
                    // 抓早了页面没就绪就抓不到，由后续轮次兜住；第 4 轮 12s 再兜一次，
                    // 多一轮机会凑满三轮（RoundCollector 满了以后多余的会被自动忽略）。
                    for (d in longArrayOf(1800, 3600, 6400, 12000)) {
                        wv.postDelayed({
                            if (bgWebView === wv) runCatching { wv.evaluateJavascript(GRAB_JS, null) }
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
            wv.postDelayed({ if (bgWebView === wv) destroyBgWebView() }, 25000L)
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
        bgGrab = null
        val wv = bgWebView ?: return
        bgWebView = null
        try {
            wv.stopLoading()
            (wv.parent as? FrameLayout)?.let { holder ->
                holder.removeView(wv)
                (holder.parent as? android.view.ViewGroup)?.removeView(holder)
            }
            wv.removeJavascriptInterface("AndroidGrab")
            wv.destroy()
        } catch (_: Exception) {}
    }

    /** Activity 销毁时释放后台抓取用的 WebView，避免它和 25s 兜底定时器一起泄漏 */
    override fun onDestroy() {
        stopBackgroundUpdate()
        super.onDestroy()
    }

    inner class BgGrab {
        private val tableRounds = RoundCollector<ParseResult>()
        private val creditRounds = RoundCollector<Map<String, String>>()
        private var roundsStarted = false

        @JavascriptInterface
        fun receive(html: String) {
            val result = JwxtParser.parseHtml(html) ?: return
            if (result.courses.isEmpty()) return
            val done = tableRounds.offer(result)
            if (!done) return
            // 三轮各查缺补漏后合并入库（一轮没抓全的课由其它轮补上）
            val r = unionRoundResults(tableRounds.all)
            runOnUiThread {
                if (bgGrab !== this) return@runOnUiThread
                Repository.replaceCourses(r.courses, r.term, keepEdited = true)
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
            runOnUiThread {
                if (bgGrab !== this) return@runOnUiThread
                Repository.applyCredits(merged)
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
        const val COURSE_HTML_JS = """(function(){
function find(doc,standard){
 var tables=doc.querySelectorAll('table');
 for(var i=0;i<tables.length;i++){
  var t=tables[i];
  if(!/(?:星期|周)\s*[一二三四五六日天]/.test(t.textContent||''))continue;
  if(standard?t.querySelector('.kbcontent,.kbcontent1'):
      t.querySelector('span.box')&&t.querySelector('div.item-box'))return true;
 }
 return false;
}
function walk(win,depth,standard){try{
 if(depth>4)return null;
 if(find(win.document,standard))return win.document.documentElement.outerHTML;
 for(var i=0;i<win.frames.length;i++){var r=walk(win.frames[i],depth+1,standard);if(r)return r;}
}catch(e){}return null;}
return walk(window,0,true)||walk(window,0,false);
})();"""
        const val GRAB_JS = "(function(){var h=$COURSE_HTML_JS;if(h)AndroidGrab.receive(h);})();"
    }
}

// 打开详情时固定课程所在的教学周，后续编辑、删除沿用同一周。
private data class CourseSelection(val course: Course, val week: Int)

private fun AppColors.materialScheme() = if (dark)
    darkColorScheme(primary = accent, onPrimary = onAccent, background = bg, surface = surface,
        onBackground = textPrimary, onSurface = textPrimary, onSurfaceVariant = textSecondary)
else
    lightColorScheme(primary = accent, onPrimary = onAccent, background = bg, surface = surface,
        onBackground = textPrimary, onSurface = textPrimary, onSurfaceVariant = textSecondary)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleApp(refreshState: MutableState<Int>) {
    val context = LocalContext.current
    var schedule by remember { mutableStateOf(Repository.loadSchedule()) }
    // 课程颜色版本号：调色盘选色时递增，触发网格重绘（SharedPreferences 变化不触发 Compose）
    var showSettings by remember { mutableStateOf(false) }
    var gridView by remember { mutableStateOf(true) }
    var detail by remember { mutableStateOf<CourseSelection?>(null) }
    var editTarget by remember { mutableStateOf<CourseSelection?>(null) }
    var deleteTarget by remember { mutableStateOf<CourseSelection?>(null) }
    var addReq by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) } // 星期,节次,查看的周
    var showTutorial by remember { mutableStateOf(Repository.showTutorial) }
    // 情侣课表：TA 的课表（解析自本机保存的情侣码）+ 是否在网格里叠加显示
    var couplePartner by remember { mutableStateOf(Repository.partner()) }
    var coupleOn by remember { mutableStateOf(Repository.coupleView) }
    var showCouple by remember { mutableStateOf(false) }
    var partnerDetail by remember { mutableStateOf<Course?>(null) }
    // 课程投票：从详情弹窗进入，独立弹窗（推荐 / 不推荐）
    var reviewTarget by remember { mutableStateOf<Course?>(null) }
    val coupleActive = coupleOn && couplePartner != null

    // 后台自动更新完成后刷新界面
    LaunchedEffect(refreshState.value) { schedule = Repository.loadSchedule() }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) schedule = Repository.loadSchedule()
    }
    val openImport = {
        (context as? MainActivity)?.stopBackgroundUpdate()
        launcher.launch(Intent(context, ImportActivity::class.java))
    }

    val (today, nowPeriod) = rememberCampusTime(schedule.campus)
    val currentWeek = remember(schedule.termStartMonday, refreshState.value, today) {
        resolveCurrentWeek(schedule.termStartMonday, today)
    }
    val systemDark = isSystemInDarkTheme()
    val th = remember(refreshState.value, systemDark) { currentAppColors(context) }
    val view = LocalView.current
    LaunchedEffect(view, th.dark) {
        val window = (context as? ComponentActivity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = !th.dark
        bars?.isAppearanceLightNavigationBars = !th.dark
    }
    // 在课表和学期列表之间切换时保留翻周位置。修改了当前周才主动跳转。
    val pagerState = rememberPagerState(initialPage = currentWeek - 1, pageCount = { 53 })
    var lastWeek by remember { mutableIntStateOf(currentWeek) }
    LaunchedEffect(currentWeek) {
        if (lastWeek != currentWeek) {
            pagerState.scrollToPage(currentWeek - 1)
            lastWeek = currentWeek
        }
    }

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

    MaterialTheme(colorScheme = th.materialScheme()) {
    // 用户图片优先。图片失效时仍能看到所选主题的背景。
    val bgUri = remember(refreshState.value) { Repository.backgroundImageUri }
    val bgDim = remember(refreshState.value) { Repository.backgroundDim }
    // 注意：这里【不能】用 key(refreshState.value) 把整棵树重建——那会重置课表翻周位置、
    // 纵向滚动、正在输入的弹窗，表现为"滑到某周后（后台刷新一来）内容突然变了/实习消失"。
    // 改为就地更新 schedule（下方各 remember 都以 refreshState 为 key 重新读取设置）。
    Scaffold(
        containerColor = th.bg,
        topBar = {
            TopAppBar(
                title = {
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        Row(
                            Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                                .clickable { expanded = true }
                                .semantics { contentDescription = "切换校区" },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (th.scene != ThemeScene.Plain &&
                                androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 360) {
                                ThemeMark(th, Modifier.size(if (th.deer) 36.dp else 32.dp))
                                Spacer(Modifier.width(8.dp))
                            }
                            Column {
                                Text("南林课程表", fontSize = 18.sp, lineHeight = 23.sp,
                                    letterSpacing = if (th.deer) 0.6.sp else LocalTextStyle.current.letterSpacing,
                                    fontWeight = FontWeight.Bold, maxLines = 1)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val campus = CampusTimes.labels[schedule.campus]?.substringBefore('(') ?: "新庄"
                                    val range = if (gridView) "第 ${pagerState.currentPage + 1} 周" else "全学期"
                                    Text("$range · $campus", fontSize = 12.sp, lineHeight = 17.sp,
                                        color = th.textSecondary, maxLines = 1)
                                    Icon(Icons.Default.ArrowDropDown, null, Modifier.size(16.dp), tint = th.textSecondary)
                                }
                            }
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            CampusTimes.labels.forEach { (key, label) ->
                                DropdownMenuItem(
                                    text = { Text(if (schedule.campus == key) "$label  ✓" else label) },
                                    onClick = {
                                        Repository.saveSchedule(Repository.loadSchedule().copy(campus = key))
                                        schedule = Repository.loadSchedule()
                                        expanded = false
                                    }
                                )
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { gridView = !gridView }) {
                        Icon(
                            if (gridView) Icons.AutoMirrored.Filled.ViewList else Icons.Default.Apps,
                            contentDescription = "切换课表/列表视图"
                        )
                    }
                    IconButton(onClick = openImport) { Icon(Icons.Default.Refresh, "更新课表") }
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
        when (th.scene) {
            ThemeScene.Starry -> StarrySky(th.dark, Modifier.fillMaxSize())
            ThemeScene.Deer -> DeerLake(th, Modifier.padding(top = pad.calculateTopPadding()))
            ThemeScene.Plain -> Unit
        }
        if (bgUri.isNotEmpty()) {
            AppBackgroundImage(uri = bgUri, dim = bgDim, tint = th.bg)
        }
        Column(Modifier.padding(pad).fillMaxSize()) {
            updateInfo?.let { (v, url, _) ->
                Text(
                    "⬇️ 发现新版本 v$v，点此查看更新公告",
                    fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    color = th.onAccent,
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
                    // 鹿鸣的湖景在底部，空课表操作放在上方的留白区。
                    Box(Modifier.fillMaxSize(), contentAlignment = if (th.deer) BiasAlignment(0f, -0.34f) else Alignment.Center) {
                        Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (th.scene != ThemeScene.Plain) ThemeMark(th, Modifier.size(if (th.deer) 80.dp else 66.dp))
                            else Text("📅", fontSize = 46.sp)
                            Spacer(Modifier.height(14.dp))
                            Text("还没有课表", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = th.textPrimary)
                            Spacer(Modifier.height(5.dp))
                            Text(
                                "从教务导入课表，或手动添加第一门课",
                                fontSize = 12.5.sp, color = th.textSecondary
                            )
                            Spacer(Modifier.height(20.dp))
                            Button(
                                onClick = openImport,
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("去导入课表")
                            }
                            TextButton(onClick = { addReq = Triple(1, 1, currentWeek) }) {
                                Text("手动添加课程", color = th.accent)
                            }
                        }
                    }
                } else {
                    // 课表 ↔ 列表 切换：淡入淡出 + 朝切换方向的轻微横滑，比硬切自然
                    AnimatedContent(
                        targetState = gridView,
                        transitionSpec = {
                            (fadeIn(tween(durationMillis = 170)) +
                                slideInHorizontally(tween(170)) { if (targetState) -it / 20 else it / 20 })
                                .togetherWith(fadeOut(tween(durationMillis = 110)))
                        },
                        label = "viewSwitch"
                    ) { isGrid ->
                        if (isGrid) {
                            TimetableView(
                                schedule, currentWeek, th, today, nowPeriod,
                                settingsKey = refreshState.value, pagerState = pagerState,
                                onCourseClick = { c, week -> detail = CourseSelection(c, week) },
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
                                else couplePartner!!.courses
                                    .groupBy { it.day }
                                    .mapValues { (_, l) -> l.sortedBy { it.startPeriod } }
                            }
                            LazyColumn(
                                Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp)
                            ) {
                                for (day in listOf(1, 2, 3, 4, 5, 6, 7, 0)) {
                                    val list = byDay[day].orEmpty()
                                    val plist = partnerByDay[day].orEmpty()
                                    if (list.isEmpty() && plist.isEmpty()) continue
                                    item(key = "h$day") {
                                        Text(
                                            if (day == 0) "整周安排" else dayName(day),
                                            fontWeight = FontWeight.Bold, fontSize = 16.sp,
                                            color = th.accent,
                                            modifier = Modifier.padding(vertical = 6.dp).deerLabel(th)
                                        )
                                    }
                                    items(list, key = { it.id }) { c ->
                                        CourseCard(c, schedule.campus, th) {
                                            detail = CourseSelection(c, currentWeek)
                                        }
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
        SettingsDialog(schedule, onDone = {
            showSettings = false
            refreshState.value++
        }, onShowTutorial = { showTutorial = true },
            partner = couplePartner,
            coupleOn = coupleActive,
            onOpenCouple = { showCouple = true },
            onToggleCouple = { on -> coupleOn = on; Repository.coupleView = on })
    }

    // 情侣课表：绑定/导入/分享/解除
    if (showCouple) {
        CoupleDialog(
            schedule = schedule,
            partner = couplePartner,
            coupleView = coupleOn,
            th = th,
            onDismiss = { showCouple = false },
            onChanged = { partner, enabled ->
                couplePartner = partner
                coupleOn = enabled
            }
        )
    }

    // TA 的课：只读详情（不提供编辑/删除，避免误改对方课表）
    val pdCourse = partnerDetail
    val pdPartner = couplePartner
    if (pdCourse != null && pdPartner != null) {
        PartnerCourseDialog(pdPartner, pdCourse, th) { partnerDetail = null }
    }

    // 课程投票：按 (课名, 老师) 聚合，投票后立刻可见
    reviewTarget?.let { rc ->
        ReviewsDialog(course = rc.name, teacher = rc.teacher, th = th) {
            reviewTarget = null
            voteTick.intValue++   // 关闭时触发入口行重新拉摘要
        }
    }

    detail?.let { selection ->
        val c0 = selection.course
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
        // 详情只列所选周的时段，避免单周调整后同时列出新旧时间。
        val sameName = remember(schedule.courses, c, selection.week) {
            sameNameCoursesThisWeek(schedule, c, selection.week)
                .filter { it.day != 0 }
                .sortedWith(compareBy({ it.day }, { it.startPeriod }))
                .ifEmpty { listOf(c) }
        }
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
                                    if (c.isLab) "实验" else "实习", fontSize = 9.sp, color = color.second,
                                    modifier = Modifier
                                        .background(th.surface.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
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
                    // 课程投票入口：唯一会上网的功能，只在服务端配好时显示
                    if (ReviewApi.enabled) {
                        Spacer(Modifier.height(8.dp))
                        ReviewEntryRow(c, th) { reviewTarget = c }
                    }
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = th.divider, thickness = 1.dp)
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("📝 备忘录", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = th.textSecondary)
                        if (noteDirty) Text("未保存", fontSize = 11.sp, color = th.textSecondary)
                    }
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
                    val action = Modifier.weight(1f)
                    TextButton(
                        modifier = action, contentPadding = PaddingValues(0.dp),
                        enabled = noteDirty,
                        onClick = {
                            // 备忘录写回表格数据；学分在编辑弹窗里改
                            Repository.updateCourseMeta(c, note.trim(), c.credit ?: "")
                            schedule = Repository.loadSchedule()
                            detail = selection.copy(course = schedule.courses.firstOrNull { it.id == c.id } ?: c0)
                        }
                    ) { Text("保存", color = if (noteDirty) th.accent else th.textSecondary) }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { editTarget = selection.copy(course = c) }, modifier = action, contentPadding = PaddingValues(0.dp)) {
                        Text("编辑", color = th.accent)
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { deleteTarget = selection.copy(course = c) }, modifier = action.testTag("detailDeleteButton"), contentPadding = PaddingValues(0.dp)) {
                        Text("删除", color = dangerRed(th))
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = close, modifier = action, contentPadding = PaddingValues(0.dp)) { Text("关闭", color = th.textSecondary) }
                }
            }
        }
    }

    // 编辑课程：可改节次 / 周次，并选择只改"所选周"还是"整个学期"
    editTarget?.let { (editing, selectedWeek) ->
        val cur = schedule.courses.firstOrNull { it.id == editing.id } ?: editing
        val sameName = sameNameCoursesThisWeek(schedule, cur, selectedWeek)
        EditCourseDialog(
            course = cur, currentWeek = selectedWeek, th = th,
            sameNameCourses = sameName,
            onDismiss = { editTarget = null },
            onConfirm = { name, teacher, location, credit, slots, weeks, onlyThisWeek, syncSameName ->
                if (slots.isEmpty() && cur.day != 0) {
                    // 时段全部清空 = 按所选范围删除（仅所选周→拆周次；整学期→整门删，防重抓导回）
                    Repository.deleteCourse(cur, onlyThisWeek, selectedWeek, syncSameName)
                } else if (syncSameName) {
                    Repository.editCourseSameName(cur, name, teacher, location, credit, slots, weeks, onlyThisWeek, selectedWeek)
                } else {
                    Repository.editCourse(cur, name, teacher, location, credit, slots, weeks, onlyThisWeek, selectedWeek)
                }
                schedule = Repository.loadSchedule()
                editTarget = null
                detail = null
                refreshState.value++   // 整界面重载，确保生效
            }
        )
    }

    // 删除课程：详情弹窗点「删除」→ 确认框里选范围（整个学期 / 仅所选周），防误删
    deleteTarget?.let { (del, selectedWeek) ->
        val cur = schedule.courses.firstOrNull { it.id == del.id } ?: del
        val sameName = sameNameCoursesThisWeek(schedule, cur, selectedWeek)
        DeleteCourseDialog(
            course = cur, currentWeek = selectedWeek, th = th,
            sameNameCourses = sameName,
            onDismiss = { deleteTarget = null },
            onConfirm = { onlyThisWeek, syncSameName ->
                Repository.deleteCourse(cur, onlyThisWeek, selectedWeek, syncSameName)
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
fun AppBackgroundImage(uri: String, dim: Int, tint: Color) {
    val context = LocalContext.current
    // 先读取尺寸，再按屏幕大小采样。避免在主线程解码整张相机原图。
    var loaded by remember(uri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(uri) {
        loaded = withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val source = Uri.parse(uri)
                val metrics = context.resources.displayMetrics
                val limit = maxOf(metrics.widthPixels, metrics.heightPixels, 1024)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, options) }
                options.inJustDecodeBounds = false
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > limit * 1.5f) {
                    options.inSampleSize *= 2
                }
                resolver.openInputStream(source)?.use { BitmapFactory.decodeStream(it, null, options) }
            }.getOrNull()
        }
    }
    val bitmap = loaded ?: return
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
    )
    // 遮罩：dim 越高越不透明（越淡），保证文字可读
    val a = (dim.coerceIn(0, 100) / 100f)
    Box(Modifier.fillMaxSize().background(tint.copy(alpha = a * 0.85f)))
}

private data class CellTextLine(val text: String, val style: TextStyle, val lines: Int, val heightPx: Int)

@Composable
private fun CourseCellText(
    name: String,
    location: String,
    teacher: String,
    color: Color,
    measurer: TextMeasurer
) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 3.dp, vertical = 2.dp)) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        if (width == 0 || height == 0) return@BoxWithConstraints
        val lines = remember(measurer, name, location, teacher, width, height) {
            fitCourseText(name, location, teacher, measurer, width, height)
        }
        val space = (height - lines.sumOf { it.heightPx }).coerceAtLeast(0)
        val gap = with(density) { (space / (lines.size + 1)).toDp().coerceAtMost(3.dp) }
        Column(Modifier.fillMaxWidth().align(Alignment.Center), verticalArrangement = Arrangement.spacedBy(gap)) {
            for (line in lines) {
                Text(
                    line.text, Modifier.fillMaxWidth(), color = color, style = line.style,
                    maxLines = line.lines, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun fitCourseText(
    name: String, location: String, teacher: String,
    measurer: TextMeasurer, width: Int, height: Int
): List<CellTextLine> {
    fun measure(text: String, font: Float, title: Boolean = false, lines: Int = Int.MAX_VALUE): CellTextLine? {
        if (text.isBlank()) return null
        val style = TextStyle(
            fontSize = font.sp,
            lineHeight = (font + 1.5f).sp,
            fontWeight = if (title) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            lineBreak = if (title) LineBreak.Heading else LineBreak.Simple
        )
        val layout = measurer.measure(
            AnnotatedString(text), style = style, maxLines = lines, overflow = TextOverflow.Ellipsis,
            constraints = Constraints.fixedWidth(width)
        )
        return CellTextLine(text, style, lines, layout.size.height)
    }

    for (font in 12 downTo 8) {
        val sub = (font - 1.5f).coerceAtLeast(8f)
        val complete = listOfNotNull(measure(name, font.toFloat(), title = true), measure(location, sub), measure(teacher, sub))
        if (complete.sumOf { it.heightPx } <= height) return complete
    }

    // 单节课或重叠卡片至少给课名留一行，剩余空间优先显示教师。
    val shortTitle = measure(name, 9f, title = true, lines = 1)
    val teacherHeight = height - (shortTitle?.heightPx ?: 0)
    val teacherText = measure(teacher, 8f, lines = 2)?.takeIf { it.heightPx <= teacherHeight }
        ?: measure(teacher, 8f, lines = 1)?.takeIf { it.heightPx < height }
    val titleHeight = height - (teacherText?.heightPx ?: 0)
    val titleLine = measure(name, 9f, title = true, lines = 2)?.takeIf { it.heightPx <= titleHeight }
        ?: shortTitle
    val roomHeight = height - (titleLine?.heightPx ?: 0) - (teacherText?.heightPx ?: 0)
    val room = measure(location, 8f, lines = 1)?.takeIf { it.heightPx <= roomHeight }
    if ((titleLine?.heightPx ?: 0) > titleHeight && teacherText != null) return listOf(teacherText)
    return listOfNotNull(titleLine, room, teacherText)
}

@Composable
fun CourseCard(c: Course, campus: String, th: AppColors, onClick: () -> Unit) {
    val times = CampusTimes.times(campus)
    val t1 = c.startTime.ifEmpty { times[c.startPeriod]?.first ?: "" }
    val t2 = c.endTime.ifEmpty { times[c.endPeriod]?.second ?: "" }
    val span = if (c.startPeriod == c.endPeriod) "第${c.startPeriod}节"
    else "第${c.startPeriod}-${c.endPeriod}节"
    val (bg, fg) = remember(c.name, th, colorTickSignal.intValue) { courseCardColor(c.name, th) }
    Card(
        onClick = onClick,
        modifier = Modifier.padding(bottom = 8.dp).fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = th.surface)
    ) {
        Row(Modifier.fillMaxWidth().padding(12.dp)) {
            Column(
                Modifier.width(82.dp).background(bg, RoundedCornerShape(10.dp)).padding(vertical = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(if (c.day == 0) "整周" else span, fontSize = 13.sp, lineHeight = 18.sp,
                    fontWeight = FontWeight.Bold, color = fg)
                if (c.day != 0 && t1.isNotEmpty() && t2.isNotEmpty()) {
                    Text("$t1–$t2", fontSize = 10.sp, lineHeight = 15.sp, color = fg)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(c.name, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 20.sp,
                    color = th.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val info = listOf(c.location, c.teacher).filter { it.isNotBlank() }.joinToString(" · ")
                if (info.isNotEmpty()) Text(info, fontSize = 13.sp, lineHeight = 18.sp, color = th.textPrimary)
                Text(weekLabel(c.weeks), fontSize = 12.sp, lineHeight = 17.sp, color = th.textSecondary)
                if (!c.note.isNullOrEmpty()) {
                    Text("📝 ${c.note}", fontSize = 12.sp, lineHeight = 17.sp, color = th.textPrimary)
                }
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
    today: LocalDate,
    nowPeriod: Int,
    settingsKey: Int,
    pagerState: PagerState,
    onCourseClick: (Course, Int) -> Unit,
    onAddCourse: (day: Int, period: Int, viewedWeek: Int) -> Unit,
    partner: PartnerSchedule? = null,
    showPartner: Boolean = false,
    onPartnerClick: (Course) -> Unit = {}
) {
    // 横向翻周手感：默认要拖过半屏才翻页（snapPositionalThreshold=0.5）、吸附动画偏软。
    // 这里调"更灵敏 + 更跟手"：拖过约 1/3 屏就翻页，吸附用无回弹的中等刚度 spring（收得更利落）。
    val pagerFling = PagerDefaults.flingBehavior(
        state = pagerState,
        pagerSnapDistance = PagerSnapDistance.atMost(1),
        snapAnimationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        snapPositionalThreshold = 0.34f
    )
    val viewedWeek = pagerState.settledPage + 1
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer(cacheSize = 192)
    // 只有父行负责纵向滚动，避免预加载的相邻周改写当前周的滚动范围。
    val bottomRows = remember(schedule.courses, viewedWeek, partner, showPartner, schedule.termStartMonday) {
        fun rows(courses: List<Course>, week: Int) =
            (courses.count { it.day == 0 && (it.weeks.isEmpty() || week in it.weeks) } + 4) / 5
        val partnerWeek = if (showPartner && partner != null)
            CoupleCode.partnerWeek(schedule.termStartMonday, partner.termStartMonday, viewedWeek) else null
        rows(schedule.courses, viewedWeek) +
            if (partnerWeek != null && partner != null) rows(partner.courses, partnerWeek) else 0
    }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    var selectedPeriod by remember { mutableIntStateOf(1) }
    // 翻周时清除选中高亮
    LaunchedEffect(viewedWeek) { selectedKey = null }
    // 外观设置只读一次；settingsKey 变化（改了设置）时重读——原先靠整树重建生效，现在显式带 key
    val showOtherWeek = remember(settingsKey) { Repository.showOtherWeekCourses }
    val startSunday = remember(settingsKey) { Repository.weekStartSunday }
    val dayCols = remember(startSunday) { if (startSunday) listOf(7, 1, 2, 3, 4, 5, 6) else (1..7).toList() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(th.surface).padding(bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(46.dp), contentAlignment = Alignment.Center) {
                Text("节次", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = th.textSecondary)
            }
            // 日期条跟随同一个 Pager 的位移。滚动帧只平移图层，日期文字无需重新布局。
            val datePage = pagerState.currentPage
            Box(
                Modifier.weight(1f).height(44.dp).clipToBounds().testTag("dateStrip")
                    .scrollable(pagerState, Orientation.Horizontal, reverseDirection = true, flingBehavior = pagerFling)
            ) {
                val firstPage = (datePage - 1).coerceAtLeast(0)
                val lastPage = (datePage + 1).coerceAtMost(pagerState.pageCount - 1)
                for (page in firstPage..lastPage) {
                    key(page) {
                        val dates = remember(schedule.termStartMonday, page, startSunday) {
                            weekDates(schedule.termStartMonday, page + 1, startSunday)
                        }
                        Row(Modifier.fillMaxWidth().graphicsLayer {
                            translationX = (page - pagerState.currentPage - pagerState.currentPageOffsetFraction) * size.width
                        }) {
                            for ((i, date) in dates.withIndex()) {
                                val isToday = date == today
                                Column(
                                    Modifier.weight(1f).padding(horizontal = 2.dp).height(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isToday) th.accent else Color.Transparent),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        if (isToday) "今天" else dayNameShort(dayCols[i]),
                                        fontSize = 12.sp, lineHeight = 17.sp,
                                        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isToday) th.onAccent else th.textPrimary
                                    )
                                    Text(
                                        date?.let { "${it.monthValue}/${it.dayOfMonth}" } ?: "",
                                        fontSize = 10.sp, lineHeight = 14.sp, maxLines = 1,
                                        color = if (isToday) th.onAccent else th.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = th.divider, thickness = 1.dp)

        // 滑到别的周时提示"回到本周"
        AnimatedVisibility(
            visible = viewedWeek != currentWeek,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(110))
        ) {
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

        WeekGridRow(bottomRows, showPartner, Modifier.weight(1f).fillMaxWidth()) { slotH ->
            // 左列：节次 + 上课时间（与课表格子共用纵向滚动状态，上下滑动时一起动）
            Column(Modifier.width(46.dp)) {
                // 当前正上的节次整列只算一次（原来每节都重新解析时间，是滑动卡顿的一处）
                val nowP = if (viewedWeek == currentWeek) nowPeriod else -1
                val campusTimes = CampusTimes.times(schedule.campus)
                for (p in 1..11) {
                    val isNow = p == nowP
                    Box(Modifier.height(slotH).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(Modifier.deerLabel(th), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "$p", fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
                                color = if (isNow) th.accent else th.textPrimary
                            )
                            val t = campusTimes[p]
                            Text(
                                t?.first ?: "", fontSize = 9.sp, lineHeight = 12.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                            Text(
                                t?.second ?: "", fontSize = 9.sp, lineHeight = 12.sp,
                                color = if (isNow) th.accent else th.textSecondary
                            )
                        }
                    }
                }
                // 按当前周和情侣课表的整周安排行数对齐左列。
                if (bottomRows > 0) {
                    Column {
                        repeat(bottomRows) { r ->
                            Box(Modifier.height(slotH * 0.78f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                if (r == 0) {
                                    Text("安排", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = th.textSecondary,
                                        modifier = Modifier.deerLabel(th))
                                }
                            }
                        }
                    }
                }
            }
            // 左右滑动切换周次，每页一周的 7 列课程
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f)
                    .height(slotH * 11 + slotH * 0.78f * bottomRows)
                    .testTag("weekPager"),
                verticalAlignment = Alignment.Top,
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
                Column(Modifier.fillMaxSize()) {
                    // 用 Column（不是 Box）纵向排列：11 节网格在上，"安排"行紧跟其下。
                    // 曾经用 Box 是为了把"整周实习"大卡片盖在网格上，那个叠加已移除；
                    // 若仍是 Box，子项默认贴顶堆叠，"安排"行会压到课表顶部（用户报的 bug）。
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().testTag("gridBody")) {
                            for ((i, d) in dayCols.withIndex()) {
                                val dayCourses = byDay[d].orEmpty()
                                val dayPartner = partnerByDay[d].orEmpty()
                                val partnerBlocks = remember(dayCourses, dayPartner, slotH) {
                                    dayPartner.map { pc ->
                                        val overlaps = dayCourses.any {
                                            it.startPeriod <= pc.endPeriod && pc.startPeriod <= it.endPeriod
                                        }
                                        val span = pc.endPeriod - pc.startPeriod + 1
                                        val fullHeight = slotH * span - 4.dp
                                        val height = if (overlaps) partnerBarHeight(slotH, span) else fullHeight
                                        val top = slotH * pc.endPeriod - 2.dp - height
                                        PartnerGridBlock(pc, top, height, overlaps)
                                    }
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(slotH * 11)
                                        .then(if (dates.getOrNull(i) == today) th.todayColumn() else Modifier)
                                        .drawBehind {
                                            // 横线标出每一节的边界，长空档也能准确找到要补的课。
                                            for (p in 1..10) {
                                                val y = size.height * p / 11f
                                                drawLine(th.divider.copy(alpha = 0.6f), Offset(0f, y),
                                                    Offset(size.width, y), 0.5.dp.toPx())
                                            }
                                        }
                                ) {
                                    Column(Modifier.fillMaxSize()) {
                                    // 键里必须带 d（星期几）：一周起点切换时每列位置对应的 d 变了，
                                    // 只按 week/inWeek 缓存会返回旧列的课（表现为"日期条换了、课表不动"）
                                    for (seg in remember(d, week, inWeek, otherWeek) {
                                        daySegments(byDay[d] ?: emptyList(), othersByDay[d] ?: emptyList())
                                    }) {
                                        val c = seg.course
                                        if (c != null) {
                                            val color = remember(c.name, th, colorTickSignal.intValue) {
                                                courseCardColor(c.name, th)
                                            }
                                            val dimmed = seg.dim
                                            val bodyAlpha = if (dimmed) 0.55f else 1f
                                            val cellSelected = !dimmed && selectedKey == "c:" + c.id
                                            val cellScale by animateFloatAsState(
                                                targetValue = if (cellSelected) 0.97f else 1f,
                                                animationSpec = tween(130),
                                                label = "cellSel"
                                            )
                                            Box(
                                                Modifier
                                                    .padding(horizontal = 1.dp, vertical = 2.dp)
                                                    .height(slotH * seg.span - 4.dp)
                                                    .fillMaxWidth()
                                                    .graphicsLayer { scaleX = cellScale; scaleY = cellScale }
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(
                                                        if (dimmed) color.first.copy(alpha = 0.30f)
                                                        else color.first
                                                    )
                                                    .then(if (th.deer && !dimmed) Modifier.deerGlaze(color.second, th.dark) else Modifier)
                                                    .then(if (cellSelected) Modifier.border(2.dp, th.accent, RoundedCornerShape(10.dp)) else Modifier)
                                                    .semantics {
                                                        onClick("打开课程详情") { onCourseClick(c, week); true }
                                                    }
                                                    .pointerInput(c, week, dimmed) {
                                                        val key = "c:${c.id}"
                                                        detectTapGestures {
                                                            if (dimmed || selectedKey == key) onCourseClick(c, week)
                                                            else selectedKey = key
                                                        }
                                                    }
                                            ) {
                                                val textPadding = remember(partnerBlocks, seg.start, seg.span, slotH) {
                                                    val top = slotH * (seg.start - 1) + 2.dp
                                                    val bottom = slotH * (seg.start + seg.span - 1) - 2.dp
                                                    courseTextPadding(top, bottom, partnerBlocks)
                                                }
                                                Box(Modifier.fillMaxSize().padding(textPadding)) {
                                                    CourseCellText(c.name, c.location, c.teacher, color.second.copy(alpha = bodyAlpha), measurer)
                                                }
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
                                            val blankSel = selectedKey == blankKey &&
                                                selectedPeriod in seg.start until (seg.start + seg.span)
                                            Box(
                                                Modifier
                                                    .padding(horizontal = 1.dp, vertical = 1.dp)
                                                    .height(slotH * seg.span - 2.dp)
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .testTag(blankKey)
                                                    .pointerInput(d, seg.start, seg.span, week) {
                                                        // 多节连空只绘制一个块，按手指落点还原实际节次。
                                                        fun periodAt(y: Float) = seg.start +
                                                            (y * seg.span / size.height).toInt().coerceIn(0, seg.span - 1)
                                                        detectTapGestures {
                                                            val period = periodAt(it.y)
                                                            if (selectedKey == blankKey && selectedPeriod == period) {
                                                                onAddCourse(d, period, week)
                                                            } else {
                                                                selectedKey = blankKey
                                                                selectedPeriod = period
                                                            }
                                                        }
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (blankSel) {
                                                    Box(
                                                        Modifier.align(Alignment.TopCenter)
                                                            .offset { IntOffset(0, (slotH * (selectedPeriod - seg.start)).roundToPx()) }
                                                            .height(slotH - 2.dp).fillMaxWidth()
                                                            .border(2.dp, th.accent, RoundedCornerShape(8.dp)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Text("+", fontSize = 15.sp, color = th.accent)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    }
                                    for (block in partnerBlocks) {
                                        PartnerCourseBlock(block, th, measurer) { onPartnerClick(block.course) }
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
                                                        .clickable { onCourseClick(b, week) }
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

/** 高度接近一屏时略微收紧行高，尽量显示完整安排。小屏仍可纵向滚动。 */
@Composable
private fun WeekGridRow(
    bottomRows: Int, showPartner: Boolean, modifier: Modifier, content: @Composable RowScope.(Dp) -> Unit
) {
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val slotH = with(density) {
            val px = (constraints.maxHeight / (11f + 0.78f * bottomRows)).toInt()
            val minHeight = maxOf((if (showPartner) 62.dp else 54.dp).roundToPx(), 43.sp.roundToPx())
            px.coerceIn(minHeight, maxOf(minHeight, 58.dp.roundToPx())).toDp()
        }
        Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("weekScroll")) {
            content(slotH)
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
        if (seg.course != null) {
            filled.add(seg)
            continue
        }
        val segEnd = seg.start + seg.span - 1
        var next = seg.start
        for (course in subs) {
            if (next > segEnd || course.startPeriod > segEnd) break
            val start = maxOf(course.startPeriod, next)
            val end = minOf(course.endPeriod, segEnd)
            if (end < start) continue
            if (start > next) filled.add(GridSeg(null, next, start - next))
            filled.add(GridSeg(course, start, end - start + 1, dim = true))
            next = end + 1
        }
        if (next <= segEnd) filled.add(GridSeg(null, next, segEnd - next + 1))
    }
    return filled
}

private fun partnerBarHeight(slot: Dp, span: Int) = (slot * span * 0.5f).coerceIn(24.dp, 64.dp)

private data class PartnerGridBlock(val course: Course, val top: Dp, val height: Dp, val overlaps: Boolean)

/** 把文字放在课程卡内最大的未遮挡区域，节次部分相交时也能留出位置。 */
private fun courseTextPadding(top: Dp, bottom: Dp, blocks: List<PartnerGridBlock>): PaddingValues {
    if (blocks.isEmpty()) return PaddingValues(0.dp)
    var cursor = top
    var freeStart = top
    var freeEnd = top
    for (block in blocks.sortedBy { it.top }) {
        if (block.top >= bottom) break
        val end = block.top + block.height
        if (end <= cursor) continue
        if (block.top - cursor > freeEnd - freeStart) {
            freeStart = cursor
            freeEnd = block.top
        }
        cursor = minOf(bottom, end)
    }
    if (bottom - cursor > freeEnd - freeStart) {
        freeStart = cursor
        freeEnd = bottom
    }
    return PaddingValues(top = freeStart - top, bottom = bottom - freeEnd)
}

/**
 * 情侣课表：TA 的课程块叠加在我的课网格上。
 * 与我的课同时段时改成底部横条（overlapOwn），我的课名在上半部分仍完整可见。
 */
@Composable
private fun PartnerCourseBlock(
    block: PartnerGridBlock,
    th: AppColors,
    measurer: TextMeasurer,
    onClick: () -> Unit
) {
    val (background, text) = partnerCardColors(th.dark)
    val shape = RoundedCornerShape(10.dp)
    val course = block.course
    Box(
        Modifier.fillMaxWidth()
            .offset(y = block.top)
            .padding(horizontal = 1.dp)
            .height(block.height)
            .clip(shape)
            .background(background)
            .border(if (block.overlaps) 2.dp else 1.5.dp, PARTNER_TINT.copy(alpha = 0.8f), shape)
            .testTag("partner:${course.id}")
            .clickable(onClick = onClick)
    ) {
        CourseCellText("❤️ ${course.name}", course.location, course.teacher, text, measurer)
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
                if (c.day != 0) add("⏰ $span" + if (t1.isNotEmpty() && t2.isNotEmpty()) "（$t1-$t2）" else "")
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
 * 课程详情里的投票入口行：显示「67% 推荐 · 12 人」摘要，点开进投票弹窗。
 * 摘要异步拉，失败时只显示「看看别人推不推荐」不报错（没网也能进弹窗）。
 */
@Composable
private fun ReviewEntryRow(c: Course, th: AppColors, onClick: () -> Unit) {
    var tally by remember(c.name, c.teacher) { mutableStateOf<ReviewApi.Tally?>(null) }
    // voteTick 变化时重新拉：在弹窗里投完票回来，入口行摘要要跟着更新
    // （原来只依赖课名/老师，投票后 key 没变 → 不会刷新，摘要还停在"还没人投"）
    LaunchedEffect(c.name, c.teacher, voteTick.intValue) {
        val r = withContext(Dispatchers.IO) { ReviewApi.tally(c.name, c.teacher) }
        if (r is ReviewApi.Result.Ok) tally = r.value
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
        Text("👍", fontSize = 15.sp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text("推荐这门课吗", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = th.textPrimary)
            val t = tally
            Text(
                when {
                    t == null -> "看看别人推不推荐"
                    t.total == 0 -> "还没人投，来投第一票"
                    else -> "${ReviewApi.rateLabel(t)} · ${t.total} 人" +
                        (if (t.mine != null) " · 已投" else "")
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
 * 课程投票弹窗：推荐率 + 两个带计数的按钮。点按钮直接投票，再点可改票。
 * 这是全 App 唯一联网的功能，顶部明示「匿名 · 云端」。没有文字，不存在审核问题。
 */
@Composable
fun ReviewsDialog(course: String, teacher: String, th: AppColors, onDismiss: () -> Unit) {
    var tally by remember { mutableStateOf<ReviewApi.Tally?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var voting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun reload() {
        loading = tally == null
        loadError = null
        scope.launch {
            when (val r = withContext(Dispatchers.IO) { ReviewApi.tally(course, teacher) }) {
                is ReviewApi.Result.Ok -> { tally = r.value; loading = false }
                is ReviewApi.Result.Fail -> { loadError = r.error; loading = false }
            }
        }
    }

    fun cast(recommend: Boolean) {
        if (voting) return
        voting = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { ReviewApi.vote(course, teacher, recommend) }
            voting = false
            when (r) {
                is ReviewApi.Result.Ok -> {
                    tally = r.value
                    loadError = null
                    Toast.makeText(
                        context, if (recommend) "已投推荐" else "已投不推荐", Toast.LENGTH_SHORT
                    ).show()
                }
                is ReviewApi.Result.Fail ->
                    Toast.makeText(context, r.error, Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(course, teacher) { reload() }

    MacDialog(color = th.surface, onDismissRequest = onDismiss) { close ->
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DialogHeader(th, "推荐这门课吗", "👍")
                Spacer(Modifier.weight(1f))
                Text("匿名 · 云端", fontSize = 10.sp, color = th.textSecondary)
            }
            Text(
                "$course" + if (teacher.isNotBlank()) " · $teacher" else "",
                fontSize = 12.sp, color = th.textSecondary, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(Modifier.height(20.dp))

            // 推荐率大字
            val t = tally
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when {
                        loading -> Text("加载中…", fontSize = 14.sp, color = th.textSecondary)
                        t == null || t.total == 0 -> {
                            Text("—", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = th.textSecondary)
                            Text("还没人投", fontSize = 12.sp, color = th.textSecondary)
                        }
                        else -> {
                            Text(
                                "${ReviewApi.percent(t.rate ?: 0.0)}%",
                                fontSize = 44.sp, fontWeight = FontWeight.Bold, color = th.accent
                            )
                            Text(
                                "${t.recommend} 人推荐 · ${t.notRecommend} 人不推荐",
                                fontSize = 12.sp, color = th.textSecondary
                            )
                        }
                    }
                }
            }
            loadError?.let {
                Text(
                    "加载失败：$it", fontSize = 11.sp, color = dangerRed(th),
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .clickable { reload() }
                        .testTag("voteRetry")
                )
            }
            Spacer(Modifier.height(20.dp))

            // 两个投票按钮：带计数，自己投的那个高亮
            val mine = t?.mine
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                VoteButton(
                    label = "推荐", count = t?.recommend ?: 0,
                    selected = mine == true, enabled = !voting && t != null,
                    color = Color(0xFF2E8B57), th = th, tag = "voteRec",
                    modifier = Modifier.weight(1f)
                ) { cast(true) }
                VoteButton(
                    label = "不推荐", count = t?.notRecommend ?: 0,
                    selected = mine == false, enabled = !voting && t != null,
                    color = Color(0xFFD2691E), th = th, tag = "voteNotRec",
                    modifier = Modifier.weight(1f)
                ) { cast(false) }
            }
            if (mine != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "你已投「${if (mine) "推荐" else "不推荐"}」，点另一个可以改",
                    fontSize = 11.sp, color = th.textSecondary,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }

            Spacer(Modifier.height(20.dp))
            Text(
                "投票匿名，只记录推荐/不推荐，不含学号。每人每门课一票。",
                fontSize = 10.sp, lineHeight = 14.sp, color = th.textSecondary
            )
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close) { Text("关闭", color = th.textSecondary) }
            }
        }
    }
}

/** 投票按钮：emoji + 文字 + 计数；选中实底，未选中描边 */
@Composable
private fun VoteButton(
    label: String,
    count: Int,
    selected: Boolean,
    enabled: Boolean,
    color: Color,
    th: AppColors,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val emoji = if (label == "推荐") "👍" else "👎"
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) color else color.copy(alpha = 0.08f))
            .border(2.dp, if (selected) color else color.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 16.dp)
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(emoji, fontSize = 28.sp)
        Spacer(Modifier.height(4.dp))
        Text(
            label, fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Color.White else th.textPrimary
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "$count 人", fontSize = 12.sp,
            color = if (selected) Color.White.copy(alpha = 0.85f) else th.textSecondary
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
    partner: PartnerSchedule?,
    coupleView: Boolean,
    th: AppColors,
    onDismiss: () -> Unit,
    onChanged: (PartnerSchedule?, Boolean) -> Unit
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var myName by remember { mutableStateOf(Repository.coupleMyName.ifBlank { "我" }) }
    var importText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var binding by remember { mutableStateOf(false) }
    var confirmUnbind by remember { mutableStateOf(false) }

    var myCode by remember(schedule, myName) { mutableStateOf<String?>(null) }
    LaunchedEffect(schedule, myName) {
        if (schedule.courses.isNotEmpty()) {
            val name = myName.ifBlank { "我" }
            myCode = withContext(Dispatchers.Default) { CoupleCode.encode(name, schedule) }
        }
    }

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
                                Repository.coupleView = on
                                onChanged(bound, on)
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
                                        confirmUnbind = false
                                        onChanged(null, false)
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
                                val code = myCode
                                val preview = if (code == null) "正在生成情侣码…" else
                                    code.take(120) + if (code.length > 120) "…" else ""
                                Text(
                                    preview, fontSize = 10.sp, lineHeight = 14.sp,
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
                            val code = myCode
                            OutlinedButton(
                                enabled = code != null,
                                onClick = {
                                    persistName()
                                    ShareUtil.copy(context, requireNotNull(code))
                                    Toast.makeText(context, "情侣码已复制", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("coupleCopy")
                            ) { Text("复制", fontSize = 12.sp) }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                enabled = code != null,
                                onClick = {
                                    persistName()
                                    ShareUtil.shareText(
                                        context, CoupleCode.shareText(requireNotNull(code)), "把情侣码发给 TA"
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
                                enabled = !binding,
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
                                        importText = txt.take(CoupleCode.MAX_TEXT_LENGTH + 1)
                                        error = null
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) { Text("从剪贴板粘贴", fontSize = 12.sp) }
                            Spacer(Modifier.weight(1f))
                            Button(
                                enabled = !binding && importText.isNotBlank(),
                                onClick = {
                                    val input = importText
                                    binding = true
                                    error = null
                                    scope.launch(Dispatchers.Main.immediate) {
                                        val decoded = withContext(Dispatchers.Default) { CoupleCode.decodeWithCode(input) }
                                        binding = false
                                        if (decoded == null) {
                                            error = "情侣码无效：请确认完整复制了 NJFUCP1: 开头的一整段"
                                        } else {
                                            val (code, boundPartner) = decoded
                                            persistName()
                                            Repository.saveValidatedPartnerCode(code)
                                            importText = ""
                                            focus.clearFocus()
                                            onChanged(boundPartner, true)
                                            Toast.makeText(
                                                context, "已绑定 ${boundPartner.name} 的课表", Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("coupleBind")
                            ) { Text(if (binding) "导入中…" else "绑定") }
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = importText,
                            onValueChange = { importText = it.take(CoupleCode.MAX_TEXT_LENGTH + 1); error = null },
                            enabled = !binding,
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
    // 常规学期为 1–20 周，后续周次默认只添加到所选周。
    var mode by remember { mutableStateOf(if (viewedWeek > 20) 3 else 0) }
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
                th, listOf("每周", "单周", "双周", "仅第 $viewedWeek 周"), mode, { mode = it },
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
        // 常规格子 32 × 20 dp；窄屏由父容器约束宽度，七列一起等分缩小。
        PeriodGrid(selected, th, onChange,
            Modifier.width(242.dp).height(240.dp).align(Alignment.CenterHorizontally))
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
                    PeriodGrid(selected, th, onChange, Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}

/** 普通与放大模式共用网格。列头、节次、触摸命中和绘制都按实际可用空间等分。 */
@Composable
private fun PeriodGrid(
    selected: Set<Pair<Int, Int>>, th: AppColors, onChange: (Set<Pair<Int, Int>>) -> Unit,
    modifier: Modifier
) {
    // pointerInput(Unit) 不会因选中集变化重启，用这两个 holder 读最新的选中集与回调
    val latestSelected = rememberUpdatedState(selected)
    val latestOnChange = rememberUpdatedState(onChange)
    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(18.dp))
            for (d in 1..7) Text(
                dayNameShort(d), fontSize = 10.sp, lineHeight = 12.sp, color = th.textSecondary,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f)
            )
        }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.width(18.dp).fillMaxHeight()) {
                for (p in 1..11) Box(
                    Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center
                ) { Text("$p", fontSize = 9.sp, lineHeight = 11.sp, color = th.textSecondary) }
            }
            Canvas(
                Modifier.weight(1f).fillMaxHeight()
                    .testTag("periodGrid")
                    .pointerInput(Unit) {
                        fun cell(x: Float, y: Float): Pair<Int, Int> =
                            ((x * 7 / size.width).toInt().coerceIn(0, 6) + 1) to
                                ((y * 11 / size.height).toInt().coerceIn(0, 10) + 1)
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
                            val painted = latestSelected.value.toMutableSet()
                            fun paint(c: Pair<Int, Int>) = if (add) painted.add(c) else painted.remove(c)
                            var lastCell = startCell
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!ch.pressed) {
                                    // 抬起：没越过 slop 且父级没消费 => 单击，切换该格
                                    if (!dragging && !cancelled && !ch.isConsumed) {
                                        paint(startCell)
                                        latestOnChange.value(painted.toSet())
                                    }
                                    break
                                }
                                if (cancelled) continue
                                if (!dragging) {
                                    if (ch.isConsumed) { cancelled = true; continue }
                                    val dx = ch.position.x - downPos.x
                                    val dy = ch.position.y - downPos.y
                                    if (dx * dx + dy * dy < slop * slop) continue
                                    dragging = true
                                    // 越界：此刻才提交起点 + 起点所在的模式（选中/擦除）
                                    paint(startCell)
                                    latestOnChange.value(painted.toSet())
                                }
                                val c = cell(ch.position.x, ch.position.y)
                                if (c != lastCell) {
                                    // 快速横拖或竖拖可能漏掉中间的触摸事件，只在同一次拖动里补齐。
                                    val (d, p) = lastCell
                                    if (d == c.first) {
                                        for (i in minOf(p, c.second) + 1 until maxOf(p, c.second)) paint(d to i)
                                    } else if (p == c.second) {
                                        for (i in minOf(d, c.first) + 1 until maxOf(d, c.first)) paint(i to p)
                                    }
                                    paint(c)
                                    lastCell = c
                                    latestOnChange.value(painted.toSet())
                                }
                                ch.consume()
                            }
                        }
                    }
            ) {
                val w = size.width / 7f
                val h = size.height / 11f
                val inset = minOf(1.dp.toPx(), w / 4f, h / 4f)
                val cellSize = Size(w - 2 * inset, h - 2 * inset)
                val radius = CornerRadius(3.dp.toPx())
                val empty = th.divider.copy(alpha = 0.68f)
                for (d in 1..7) for (p in 1..11) {
                    drawRoundRect(
                        color = if ((d to p) in selected) th.accent else empty,
                        topLeft = Offset(w * (d - 1) + inset, h * (p - 1) + inset),
                        size = cellSize, cornerRadius = radius
                    )
                }
            }
        }
    }
}

/** 仅合并同一天连续的格子，保留中间未选的空档。 */
fun slotsToRuns(slots: Set<Pair<Int, Int>>): List<Triple<Int, Int, Int>> = buildList {
    for ((day, period) in slots.sortedWith(compareBy({ it.first }, { it.second }))) {
        val prev = lastOrNull()
        if (prev != null && prev.first == day && prev.third + 1 == period) {
            this[lastIndex] = prev.copy(third = period)
        } else {
            add(Triple(day, period, period))
        }
    }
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
    val canThisWeek = course.weeks.isEmpty() || currentWeek in course.weeks
    var thisWeekOnly by remember { mutableStateOf(false) }
    var syncSameName by remember { mutableStateOf(sameNameCount > 1) }
    // 时段全部清空 = 按所选范围删除这门课（普通课）；整周课清空=保持整周，不算删除
    val deletingByClearing = course.day != 0 && slots.isEmpty()
    val editedWeeks = remember(weeksText) { parseEditedWeeks(weeksText) }
    val weeks = when {
        thisWeekOnly -> listOf(currentWeek)
        deletingByClearing -> course.weeks
        else -> editedWeeks
    }
    val valid = name.isNotBlank() && weeks != null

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
                            (if (thisWeekOnly) "只删第 $currentWeek 周" else "整个学期都删") + "）。",
                        fontSize = 11.sp, lineHeight = 15.sp, color = dangerRed(th)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (canThisWeek) {
                SegmentedControl(
                    th, listOf("整个学期", "仅第 $currentWeek 周"),
                    if (thisWeekOnly) 1 else 0, { thisWeekOnly = it == 1 },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
            }
            if (!thisWeekOnly) {
                SettingField(th, "🗓️", weeksText, { weeksText = it }, "周次（如 1-16,18）", padded = false,
                    modifier = Modifier.testTag("editWeeksField"))
                if (weeks == null) {
                    Text("请输入 1–53 之间的周次，如 1-16,18", fontSize = 12.sp, color = dangerRed(th))
                } else if (!deletingByClearing && weeksText.isBlank()) {
                    Text("留空表示全学期", fontSize = 11.sp, color = th.textSecondary)
                }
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
                    Text("同步修改第 $currentWeek 周所有「${course.name}」课（共 $sameNameCount 节）", fontSize = 13.sp, color = th.textPrimary)
                }
                if (syncSameName) {
                    Text(
                        "第 $currentWeek 周这几节会一起改（名称/老师/教室/时段）。取消勾选则只改这一节。",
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
                        weeks ?: return@Button,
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
                        "第 $currentWeek 周所有「${course.name}」课一起删（共 $sameNameCount 节）",
                        fontSize = 13.sp, color = th.textPrimary
                    )
                }
                if (syncSameName) {
                    Text(
                        "第 $currentWeek 周这几节会一起删除。取消勾选则只删这一节。",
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

/** 跨天、上下课和设备时间变化后及时更新。只在日期或节次改变时触发重组。 */
@Composable
private fun rememberCampusTime(campus: String): Pair<LocalDate, Int> {
    val context = LocalContext.current
    fun readClock() = LocalDate.now() to nowPeriodIndex(campus)
    val clock = remember(campus) { mutableStateOf(readClock()) }
    DisposableEffect(context, clock) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { clock.value = readClock() }
        }
        val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return clock.value
}

/** 上课时刻计入当前节，下课时刻起不再高亮。 */
fun nowPeriodIndex(campus: String, now: LocalTime = LocalTime.now()): Int {
    val times = CampusTimes.times(campus)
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
    var paletteId by remember { mutableStateOf(Repository.paletteId.coerceIn(PALETTE_NAMES.indices)) }
    var customHue by remember { mutableStateOf(Repository.customHue) }
    var invert by remember { mutableStateOf(Repository.invert) }
    // 预览只改变弹窗，点击保存才写入设置。取消时保留原主题。
    val dark = resolveDark(mode, invert, isSystemInDarkTheme())
    val th = remember(dark, paletteId, customHue) { appColors(dark, paletteId, customHue) }
    var startSunday by remember { mutableStateOf(Repository.weekStartSunday) }
    var checkUp by remember { mutableStateOf(Repository.checkUpdate) }
    var showOther by remember { mutableStateOf(Repository.showOtherWeekCourses) }
    var bgUri by remember { mutableStateOf(Repository.backgroundImageUri) }
    var bgDim by remember { mutableStateOf(Repository.backgroundDim) }
    // 更新公告（设置里手动查看）
    val annScope = rememberCoroutineScope()
    var annLoading by remember { mutableStateOf(false) }
    var annInfo by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    val updateScope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<List<String>?>(null) }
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

    MaterialTheme(colorScheme = th.materialScheme()) {
    MacDialog(color = th.surface, onDismissRequest = onDone) { close ->
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设置", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = th.textPrimary,
                    modifier = Modifier.focusable())
                Spacer(Modifier.weight(1f))
                Text("v${MainActivity.currentVersionName(context)}", fontSize = 11.sp, color = th.textSecondary)
            }
            LazyColumn(
                Modifier.weight(1f, fill = false).heightIn(max = 560.dp)
                    .fillMaxWidth().testTag("settingsList")
            ) {
                item(key = "palette") {
                    Column {
                        SectionTitle("色系", th.accent, "🎨")
                        SettingsCard(th) {
                            PaletteSwatchRow(
                                th,
                                selectedIndex = if (customHue in 0..359) -1 else paletteId,
                                onSelect = { paletteId = it; customHue = -1 },
                                onCustom = { if (customHue !in 0..359) customHue = 210 }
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
                    }
                }
                item(key = "appearance") {
                    Column {
                        SectionTitle("外观", th.accent, "🌗")
                        SettingsCard(th) {
                            Column(Modifier.padding(14.dp)) {
                                Text("主题模式", fontSize = 14.sp, color = th.textPrimary)
                                Spacer(Modifier.height(8.dp))
                                SegmentedControl(
                                    th, listOf("系统", "浅色", "深色"),
                                    when (mode) { "light" -> 1; "dark" -> 2; else -> 0 },
                                    { mode = listOf("auto", "light", "dark")[it] },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            SettingsDivider(th)
                            SettingsSwitchRow(th, "🌓", SETTING_TINTS[4], "反色", invert, { invert = it },
                                subtitle = "在当前模式上翻转明暗")
                            SettingsDivider(th)
                            SettingsSwitchRow(th, "👀", SETTING_TINTS[1], "显示非本周课程", showOther, { showOther = it },
                                subtitle = "其他周的课半透明显示")
                        }
                    }
                }
                item(key = "weekStart") {
                    Column {
                        SectionTitle("一周起点", th.accent, "📅")
                        SettingsCard(th) {
                            Column(Modifier.padding(14.dp)) {
                                Text("每周从哪天开始", fontSize = 14.sp, color = th.textPrimary)
                                Spacer(Modifier.height(8.dp))
                                SegmentedControl(
                                    th, listOf("周一", "周日"),
                                    if (startSunday) 1 else 0,
                                    { startSunday = it == 1 },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
                item(key = "account") {
                    Column {
                        SectionTitle("账号与导入", th.accent, "👤")
                        SettingsCard(th) {
                            SettingField(th, "🆔", user, { user = it }, "学号 / 账号")
                            SettingsDivider(th)
                            SettingField(th, "🔑", pass, { pass = it },
                                if (savePass) "密码（已保存，留空不改）" else "密码",
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password)
                            SettingsDivider(th)
                            SettingField(th, "🔗", url, { url = it }, "教务网址（默认课表页，可改）")
                            SettingsDivider(th)
                            SettingsSwitchRow(th, "💾", SETTING_TINTS[0], "保存密码", savePass, { savePass = it },
                                subtitle = "仅存本机，不上传")
                            SettingsDivider(th)
                            SettingsSwitchRow(th, "🔄", SETTING_TINTS[2], "打开时自动更新", auto, { auto = it },
                                subtitle = "每次启动同步教务最新课表")
                        }
                    }
                }
                item(key = "couple") {
                    Column {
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
                    }
                }
                item(key = "background") {
                    Column {
                        SectionTitle("背景图片", th.accent, "🖼️")
                        SettingsCard(th) {
                            SettingsRow(
                                th, "🖼️", SETTING_TINTS[5], "自定义背景",
                                subtitle = if (th.scene != ThemeScene.Plain && bgUri.isNotEmpty())
                                    "清除图片后可看到${PALETTE_NAMES[paletteId]}背景" else "选择本机图片作为课表背景"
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
                                    ) { Text(if (bgUri.isEmpty()) "选图" else "更换", fontSize = 12.sp) }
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
                                    Text("遮罩强度", fontSize = 12.sp, color = th.textSecondary)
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
                    }
                }
                item(key = "update") {
                    Column {
                        SectionTitle("更新", th.accent, "🔄")
                        SettingsCard(th) {
                            SettingsSwitchRow(th, "🔔", SETTING_TINTS[2], "自动检查新版本", checkUp, { checkUp = it },
                                subtitle = "打开时后台访问 GitHub")
                            SettingsDivider(th)
                            // 手动检查：到 GitHub 搜索最新 Release，有新版直接给下载入口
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
                                    updateScope.launch {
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
                    }
                }
                item(key = "term") {
                    Column {
                        SectionTitle("学期", th.accent, "🗓️")
                        SettingsCard(th) {
                            SettingsRow(
                                th, "📆", SETTING_TINTS[3], "第一周周一", subtitle = start,
                                onClick = {
                                    val cal = Calendar.getInstance()
                                    DatePickerDialog(context, { _, y, m, d ->
                                        start = LocalDate.of(y, m + 1, d).toString()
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
                    }
                }
                item(key = "export") {
                    Column {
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
                    }
                }
                item(key = "about") {
                    Column {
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
                    if (start != schedule.termStartMonday) Repository.saveSchedule(Repository.loadSchedule().copy(termStartMonday = start))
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
                    "➕ 双击空白格" to "在对应节次添加课程。空课表可直接点「手动添加课程」。",
                    "↔️ 左右滑动" to "翻周时日期条同步移动。编辑或删除时，可选择只改正在查看的那一周。",
                    "🔝 顶栏按钮" to "点左上角切换校区。右侧依次为课表或列表、更新课表、情侣课表和设置。",
                    "💞 情侣课表" to "点顶栏爱心：把自己的课表变成「情侣码」发给 TA，再导入 TA 的情侣码，两张课表就叠在一起。粉色卡片是 TA 的课（点开只读，不会误改）；与自己的课同时段时上下显示。再点一下爱心可随时收起。",
                    "🎨 设置" to "在「色系」中预览鹿鸣、星空等 ${PALETTE_NAMES.size} 套主题或自定义色相。可切换深浅色、设置一周起点和学期第一周日期。",
                    "🔄 自动更新" to "在设置里保存账号密码后，打开 App 会自动同步教务最新课表；同步失败不影响已保存的课表。自动更新会保留手动添加、修改和删除的课程记录。",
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
fun resolveCurrentWeek(startMonday: String, today: LocalDate = LocalDate.now()): Int {
    if (Repository.weekOverride in 1..53) return Repository.weekOverride
    return try {
        val monday = LocalDate.parse(startMonday, DATE_FMT)
        val start = if (Repository.weekStartSunday) monday.minusDays(1) else monday
        val diff = ChronoUnit.DAYS.between(start, today)
        (diff / 7 + 1).coerceIn(1L, 53L).toInt()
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
