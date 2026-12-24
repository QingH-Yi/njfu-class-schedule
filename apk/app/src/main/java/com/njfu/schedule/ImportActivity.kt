package com.njfu.schedule

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import kotlin.coroutines.resume

/** 导入教务课表，核对来源字段后再保存。 */
class ImportActivity : ComponentActivity() {
    private lateinit var th: AppColors
    private lateinit var status: TextView
    private lateinit var grabButton: Button
    private lateinit var browserHost: FrameLayout
    private var browser: WebView? = null
    private var popup: WebView? = null
    private var importJob: Job? = null
    private var savedCourses = false

    @Volatile private var creditCapture: CreditCapture? = null

    private class CreditCapture {
        val rounds = RoundCollector<String>()
        val done = CompletableDeferred<Unit>()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Repository.init(this)
        th = currentAppColors(this)

        if (savedInstanceState?.getBoolean("savedCourses") == true) {
            setResult(RESULT_OK)
            finish()
            return
        }

        val root = createImportView()
        setContentView(root)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !th.dark
            isAppearanceLightNavigationBars = !th.dark
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val page = browser
                if (!savedCourses && importJob?.isActive != true && page?.canGoBack() == true) {
                    page.goBack()
                } else {
                    closeImport()
                }
            }
        })

        // 先画出标题和状态，再初始化 WebView，避免在窗口首帧内加载浏览器。
        root.doOnPreDraw {
            root.post {
                if (isFinishing || isDestroyed) return@post
                importJob = lifecycleScope.launch {
                    if (!tryAutomaticImport()) openBrowser(savedInstanceState?.getBundle("browser"))
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun createImportView(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(th.surface.toArgb())
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }

        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(10), dp(4))
        }
        val back = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            contentDescription = "返回"
            text = "‹"
            textSize = 26f
            setTextColor(th.textPrimary.toArgb())
            minWidth = dp(48)
            minimumWidth = dp(48)
            setOnClickListener { closeImport() }
        }
        toolbar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        val title = TextView(this).apply {
            text = "导入课表"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(th.textPrimary.toArgb())
        }
        toolbar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        grabButton = Button(this).apply {
            text = "抓取课表"
            textSize = 13f
            setTextColor(th.onAccent.toArgb())
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(th.accent.toArgb())
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(14), 0, dp(14), 0)
            stateListAnimator = null
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { startManualImport() }
        }
        toolbar.addView(grabButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        root.addView(toolbar)

        browserHost = FrameLayout(this).apply { setBackgroundColor(th.bg.toArgb()) }
        root.addView(browserHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        status = TextView(this).apply {
            text = "正在打开教务系统…"
            textSize = 12f
            setTextColor(th.textSecondary.toArgb())
            setPadding(dp(14), dp(8), dp(14), dp(8))
            accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private suspend fun tryAutomaticImport(): Boolean {
        val login = CampusSession.current(this) ?: return false
        val savedCookies = SchoolSession.forImport(this,login.user)
        if (SchoolSession.preferWebImport(this, login.user, savedCookies)) return false
        if (Repository.editedCourses().isNotEmpty() ||
            Repository.deletedKeys().isNotEmpty()) return false

        val update = withContext(Dispatchers.IO) {
            try {
                val response = HttpGrabber.grab(
                    login.user, "", Repository.loadSchedule().term, savedCookies
                ) { message -> runOnUiThread { if (!isFinishing && !isDestroyed) status.text = message } }
                val parsed = JwxtParser.parseHtml(response.tableHtml)?.takeIf { it.courses.isNotEmpty() }
                    ?: return@withContext null
                val capture = ScheduleCapture.verify(parsed, listOfNotNull(response.creditHtml))
                val archive = ScheduleArchive.save(this@ImportActivity, capture)
                if (capture.needsReview) return@withContext null
                Triple(capture, archive, response.cookies)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } ?: return false

        val (capture, archive, cookies) = update
        if (CampusSession.current(this)?.user != login.user) return false
        SchoolSession.afterImport(this,login.user,cookies)
        saveCourses(capture, keepEdited = false)
        finishImport(capture, archive)
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openBrowser(previousState: Bundle?) {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
            setGrabEnabled(false)
            status.text = "当前 WebView 不支持账号隔离。请更新 Android System WebView 或 Chrome 后重试，原课表不会改变。"
            return
        }
        val owner = CampusSession.current(this)?.user.orEmpty()
        val page = WebView(this)
        val cookies = SchoolSession.attach(page, owner)
        page.apply {
            setBackgroundColor(th.bg.toArgb())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.setNeedInitialFocus(false)
            settings.userAgentString = MainActivity.DESKTOP_UA
            settings.setSupportMultipleWindows(true)
        }
        browser = page
        page.addJavascriptInterface(CreditBridge(), "AndroidGrab")
        page.webViewClient = object : WebViewClient() {
            private var failed = false

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                failed = false
                setGrabEnabled(false)
                if (importJob?.isActive != true) status.text = "正在加载教务页面…"
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (browser !== view || isFinishing || failed || importJob?.isActive == true) return
                lifecycleScope.launch(Dispatchers.IO) { cookies.flush() }
                val onLoginPage = url?.let { android.net.Uri.parse(it).host.equals("uia.njfu.edu.cn", ignoreCase = true) } == true
                setGrabEnabled(!onLoginPage)
                status.text = if (onLoginPage) "请本人在学校页面完成登录或验证码。已有课表保持不变。"
                    else "打开「学期理论课表」，再点「抓取课表」。"
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || browser !== view) return
                failed = true
                status.text = "教务页面加载失败，请返回后重试。"
            }
        }
        page.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                popup?.destroy()
                popup = WebView(view.context).apply {
                    SchoolSession.attach(this, owner)
                    settings.userAgentString = MainActivity.DESKTOP_UA
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            page.loadUrl(request.url.toString())
                            page.post {
                                if (popup === view) {
                                    popup = null
                                    view.destroy()
                                }
                            }
                            return true
                        }
                    }
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }
        browserHost.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (previousState == null || page.restoreState(previousState) == null) page.loadUrl(importUrl())
    }

    private fun setGrabEnabled(enabled: Boolean) {
        grabButton.isEnabled = enabled
        grabButton.alpha = if (enabled) 1f else 0.55f
    }

    private fun startManualImport() {
        val page = browser ?: return
        if (importJob?.isActive == true) return
        setGrabEnabled(false)
        status.text = "正在抓取课表…"
        importJob = lifecycleScope.launch {
            try {
                val parsed = captureSchedule(page)
                if (parsed == null) {
                    status.text = "未识别到课表。请打开「学期理论课表」并选好学期后再试。"
                    return@launch
                }
                status.text = "正在核对教师、学分、教室、周次和节次…"
                val term = parsed.term.ifEmpty { Repository.loadSchedule().term }
                val credit = CreditCapture()
                creditCapture = credit
                page.evaluateJavascript(loadKbJs(term), null)
                withTimeoutOrNull(20_000L) { credit.done.await() }
                val (capture, archive) = withContext(Dispatchers.IO) {
                    val capture = ScheduleCapture.verify(parsed, credit.rounds.all)
                    capture to ScheduleArchive.save(this@ImportActivity, capture)
                }
                val keepEdited = confirmImport(capture) ?: return@launch
                saveCourses(capture, keepEdited)
                finishImport(capture, archive)
            } finally {
                creditCapture = null
                if (!savedCourses && !isFinishing && !isDestroyed) setGrabEnabled(true)
            }
        }
    }

    private suspend fun captureSchedule(page: WebView): ParseResult? {
        val rounds = mutableListOf<ParseResult>()
        withTimeoutOrNull(7_000L) {
            repeat(3) { round ->
                if (round > 0) delay(250)
                val json = suspendCancellableCoroutine<String?> { callback ->
                    page.evaluateJavascript(MainActivity.COURSE_HTML_JS) { result ->
                        if (callback.isActive) callback.resume(result)
                    }
                }
                withContext(Dispatchers.Default) {
                    runCatching {
                        val html = json?.let { JSONTokener(it).nextValue() as? String }
                        html?.let(JwxtParser::parseHtml)?.takeIf { it.courses.isNotEmpty() }
                    }.getOrNull()
                }?.let { rounds.add(it) }
            }
        }
        return if (rounds.isEmpty()) null else withContext(Dispatchers.Default) { unionRoundResults(rounds) }
    }

    private suspend fun confirmImport(capture: ScheduleCapture): Boolean? {
        val edited = Repository.editedCourses().isNotEmpty()
        val deleted = Repository.tombstonedCoursesIn(capture.rows.map { it.course })
        if (capture.needsReview && !confirmPartialCapture(capture)) return null
        if (!edited && deleted.isEmpty()) return false
        val keepLabel = if (deleted.isEmpty()) "保留修改" else if (edited) "保留我的" else "保留删除"
        val replaceLabel = if (edited) "用教务的" else "恢复导入"
        val description = if (edited && deleted.isNotEmpty()) "你手动修改过课表，也删除过 ${deleted.joinToString("、")}。"
            else if (edited) "你手动修改过课表。"
            else "教务课表里仍有你删除过的课程：${deleted.joinToString("、")}。"
        return suspendCancellableCoroutine { callback ->
            val alertTheme = if (th.dark) android.R.style.Theme_Material_Dialog_Alert
                else android.R.style.Theme_Material_Light_Dialog_Alert
            val dialog = AlertDialog.Builder(this, alertTheme)
                .setTitle("本次导入如何处理本机修改？")
                .setMessage(description)
                .setPositiveButton(keepLabel) { _, _ -> callback.resume(true) }
                .setNegativeButton(replaceLabel) { _, _ -> callback.resume(false) }
                .create()
            dialog.setOnDismissListener {
                if (callback.isActive) {
                    status.text = "已取消导入。"
                    callback.resume(null)
                }
            }
            callback.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }
    }

    private suspend fun confirmPartialCapture(capture: ScheduleCapture): Boolean =
        suspendCancellableCoroutine { callback ->
            val dialog = AlertDialog.Builder(this)
                .setTitle("课表数据需要核对")
                .setMessage(buildString {
                    append("抓取到 ${capture.rows.size} 条课程记录。")
                    if (capture.unmappedCells > 0) append("有 ${capture.unmappedCells} 个源格无法识别。")
                    if (capture.fieldSummary.isNotEmpty()) append("教务页面未核实：${capture.fieldSummary}。")
                    append("继续将使用本次抓取结果。")
                })
                .setPositiveButton("继续导入") { _, _ -> callback.resume(true) }
                .setNegativeButton("取消") { _, _ -> callback.resume(false) }
                .create()
            dialog.setOnDismissListener { if (callback.isActive) callback.resume(false) }
            callback.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }

    private fun saveCourses(capture: ScheduleCapture, keepEdited: Boolean) {
        Repository.replaceCourses(capture.rows.map { it.course }, capture.term, keepEdited)
        savedCourses = true
        setResult(RESULT_OK)
    }

    private fun finishImport(capture: ScheduleCapture, archive: ScheduleArchive.Status) {
        val text = buildString {
            append("已导入 ${capture.rows.size} 条课程记录")
            if (capture.fieldSummary.isNotEmpty()) append("。未核实：${capture.fieldSummary}")
            if (!archive.local) append("。本机归档失败")
            if (archive.remote == false) append("。服务器归档失败")
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        finish()
    }

    private inner class CreditBridge {
        @JavascriptInterface
        fun receiveKb(html: String) {
            val pending = creditCapture ?: return
            if (pending.rounds.offer(html)) pending.done.complete(Unit)
        }
    }

    private fun importUrl(): String =
        Repository.jwUrl.ifBlank { "https://jwxt.njfu.edu.cn/jsxsd/framework/xsMainV.jsp" }

    private fun closeImport() {
        importJob?.cancel()
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("savedCourses", savedCourses)
        browser?.let { page -> outState.putBundle("browser", Bundle().also { page.saveState(it) }) }
    }

    override fun onDestroy() {
        importJob?.cancel()
        popup?.destroy()
        popup = null
        browser?.let { page ->
            browser = null
            page.removeJavascriptInterface("AndroidGrab")
            page.stopLoading()
            browserHost.removeView(page)
            page.destroy()
        }
        SchoolSession.clearGuest(this)
        super.onDestroy()
    }
}
