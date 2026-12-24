package com.njfu.schedule

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.*
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import java.util.UUID
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val ICARD_HOME = "https://icard.njfu.edu.cn/plat/shouyeUser"
internal const val BAIMA_SERVICE = "白马杉苑1-5幢竹1幢电费"
internal fun configureCardViewport(settings: WebSettings) {
    settings.apply {
        useWideViewPort = true
        loadWithOverviewMode = true
        // Preserve proportions on fixed-height login forms. Allow whole-page zoom.
        textZoom = 100
        builtInZoomControls = true
        displayZoomControls = false
    }
}
private val cardSso by lazy {
    val target = "https://icard.njfu.edu.cn/berserker-base/redirect?url=" + Uri.encode(ICARD_HOME) + "&type=url"
    "https://icard.njfu.edu.cn/berserker-auth/cas/login/wisedu?targetUrl=" + Uri.encode(target)
}

internal fun schoolPage(url: Uri): Boolean {
    val host = url.host.orEmpty().lowercase()
    return url.scheme == "https" && url.userInfo == null && url.port in listOf(-1,443) &&
        (host.endsWith(".njfu.edu.cn") || host in setOf("open.weixin.qq.com", "mp.weixin.qq.com"))
}

internal data class Dorm(val service: String, val building: String, val room: String, val floor: String = "") {
    fun valid() = service.length in 2..50 && (service == XZ_STUDENT_LIGHT || Regex("电费|电控|用电|购电").containsMatchIn(service)) &&
        !Regex("支付|充值|确认|立即|提交|金额|应缴").containsMatchIn(service) &&
        Regex("""[\p{L}0-9()、·~\-]+""").matches(service) &&
        Regex("""[\p{L}0-9()·\-]{1,30}""").matches(building) && !building.startsWith("选择") &&
        Regex("""[\p{L}0-9\-]{1,24}""").matches(room) && room.any(Char::isDigit) &&
        Regex("""[\p{L}0-9\-]{0,12}""").matches(floor)

    fun json() = JsonObject().apply {
        addProperty("service",service)
        addProperty("building",building)
        addProperty("room",room)
        addProperty("floor",floor)
    }

    companion object {
        fun parse(obj: JsonObject): Dorm? = runCatching {
            Dorm(obj["service"].asString, obj["building"].asString, obj["room"].asString,
                obj["floor"]?.asString.orEmpty()).takeIf { it.valid() }
        }.getOrNull()
    }
}

internal data class PowerRecord(val dorm: Dorm, val value: String = "", val at: Long = 0,
    val baseValue: String = value, val baseAt: Long = at, val unit: String = "度", val fee: String? = null) {
    fun readingLabel() = if (at > 0) "$value $unit" else "—"
    fun updatedLabel() = if (at > 0) "上次确认 " + label() else "等待首次查询"
    fun withHistory(old: PowerRecord?): PowerRecord {
        if (unit != "度" || old == null || old.unit != unit || old.dorm != dorm || old.at <= 0 || old.at >= at ||
            value.toDouble() > old.value.toDouble() || at - old.baseAt > 14L * 86400000L) return this
        return copy(baseValue = old.baseValue, baseAt = old.baseAt)
    }

    fun daysLeft(): String? {
        if (unit != "度") return null
        val amount = value.toDoubleOrNull() ?: return null
        val consumed = (baseValue.toDoubleOrNull() ?: return null) - amount
        if (amount <= 0 || consumed <= 0 || at - baseAt < 6 * 3600000L) return null
        return String.format(java.util.Locale.ROOT, "%.1f", amount * (at - baseAt) / 86400000.0 / consumed)
    }

    fun encode() = dorm.json().apply {
        addProperty("value", value)
        addProperty("at", at)
        addProperty("baseValue", baseValue)
        addProperty("baseAt", baseAt)
        addProperty("unit", unit)
        fee?.let { addProperty("fee", it) }
    }.toString()
    fun label(): String = Instant.ofEpochMilli(at).atZone(ZoneId.of("Asia/Shanghai"))
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    companion object {
        fun parse(raw: String?): PowerRecord? = runCatching {
            val obj = JsonParser.parseString(raw ?: return null).asJsonObject
            val dorm = Dorm.parse(obj) ?: return null
            val value = obj["value"]?.asString.orEmpty()
            val at = obj["at"]?.asLong ?: 0
            val unit = obj["unit"]?.asString ?: "度" // earlier records only supported kWh
            if (at > 0 && validValue(value) && unit in setOf("元","度")) PowerRecord(dorm, value, at,
                obj["baseValue"]?.asString ?: value, obj["baseAt"]?.asLong ?: at, unit,
                obj["fee"]?.asString?.takeIf { unit == "度" && validValue(it) }) else PowerRecord(dorm)
        }.getOrNull()
        fun validValue(value: String) = Regex("""-?\d{1,6}(?:\.\d{1,4})?""").matches(value)
        fun fromPage(page: JsonObject, expected: Dorm?, at: Long): PowerRecord? = runCatching {
            if (page["stage"].asString != "reading") return null
            val dorm = Dorm.parse(page["profile"].asJsonObject) ?: return null
            if (expected != null && dorm != expected) return null
            val value = page["value"].asString
            val unit = page["unit"]?.asString ?: "度"
            if (validValue(value) && unit in setOf("元","度")) PowerRecord(dorm, value, at, unit = unit,
                fee = page["fee"]?.asString?.takeIf { unit == "度" && validValue(it) }) else null
        }.getOrNull()
    }
}

internal val LocalPower = staticCompositionLocalOf<DormPower> { error("Missing campus power session") }

internal fun homeMeterDue(bound: Boolean, busy: Boolean, loginNeeded: Boolean, interactive: Boolean,
    force: Boolean, now: Long, lastAttempt: Long, readingAt: Long): Boolean =
    bound && !busy && !loginNeeded && !interactive &&
        (force || ((lastAttempt == 0L || now - lastAttempt !in 0L..59_999L) &&
            (readingAt == 0L || now - readingAt !in 0L..299_999L)))

internal data class MeterHttpIssue(val message:String, val loginNeeded:Boolean=false)
internal fun meterHttpIssue(code:Int): MeterHttpIssue? = when (code) {
    401 -> MeterHttpIssue("学校登录已过期，请重新验证；宿舍和上次读数已保留。",true)
    403 -> MeterHttpIssue("学校没有允许当前账号访问该服务；未更新宿舍读数。")
    429 -> MeterHttpIssue("学校提示查询过于频繁，请稍后再试；未更新读数。")
    in 500..599 -> MeterHttpIssue("学校电费服务暂时不可用；未更新读数。")
    in 400..499 -> MeterHttpIssue("学校页面未能加载；未更新读数。")
    else -> null
}

/** A detached/failed renderer need not ever call us back. Late replies are discarded. */
internal suspend fun meterProbe(timeoutMs:Long = 4000, request: (((String?) -> Unit) -> Unit)):String? =
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<String> { continuation ->
            request { reply -> if (continuation.isActive) continuation.resumeWith(Result.success(reply ?: "null")) }
        }
    }

@Composable
internal fun rememberDormPower(ctx: Context, owner: String, loginRevision: Int = 0): DormPower {
    // Re-authenticating the same account rotates its isolated profile. Never keep the
    // old WebView (or a sticky login warning) attached to the new session.
    val profile = remember(owner,ctx,loginRevision) { SchoolSession.profile(ctx,owner) }
    val state = remember(owner,ctx,profile) { DormPower(ctx,owner) }
    DisposableEffect(state) { onDispose { state.dispose() } }
    return state
}

/**
 * One WebView per active account. It stays alive between the service screen and Home,
 * including sites which keep the current session in sessionStorage. Persistent cookies and
 * localStorage are managed by the WebView profile. No credentials enter the page script.
 */
internal class DormPower(private val ctx: Context, private val owner: String) {
    private val prefs = ctx.getSharedPreferences("campus_power",Context.MODE_PRIVATE)
    private val storeKey = "room:$owner"
    private val profileKey = SchoolSession.profileKey(owner)
    val canRemember = owner.isNotBlank()
    private val script by lazy { ctx.assets.open("power.js").bufferedReader().use { it.readText() } }
    private val meterReader by lazy { ctx.assets.open("power-reading.js").bufferedReader().use { it.readText() } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private var generation = 0
    private var cookies: CookieManager? = null
    private var browser: WebView? = null
    private class Timing {
        var attempted = 0L
        val retry = MeterRetry()
    }
    private val timings = mutableMapOf<Dorm?,Timing>()
    private var activeDorm:Dorm? = null
    private var skipNextMeter = false
    private fun timing(dorm:Dorm?) = timings.getOrPut(dorm) { Timing() }
    private val retry get() = timing(activeDorm).retry
    private var lastAttempt:Long
        get() = timing(activeDorm).attempted
        set(value) { timing(activeDorm).attempted=value }
    private val homeHost = MeterWindowHost()
    private var homeRoot:android.view.ViewGroup? = null
    private var manual = false
    private var inPowerPage = false
    private var pageResumed = false
    private var resumePageRead = false
    private var homeJob = false
    private var failedPage = false
    private var cardUnauthorized = false
    private var pendingVerification = false
    private var guestSso = false
    var record by mutableStateOf<PowerRecord?>(null)
        private set
    var other by mutableStateOf<PowerRecord?>(null)
        private set
    val readings get() = listOfNotNull(record,other).sortedBy { it.dorm.xzMeter()?.light == false }
    val failures = mutableStateMapOf<Dorm,String>()
    init {
        val raw = if (canRemember) CampusVault.load(ctx,storeKey) else null
        record = PowerRecord.parse(raw)
        other = record?.restoreOther(raw)
    }
    var status by mutableStateOf("")
        private set
    var host by mutableStateOf("icard.njfu.edu.cn")
        private set
    var loading by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var needsLogin by mutableStateOf(false)
        private set
    var canBack by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set

    private fun stop() {
        generation++
        task?.cancel()
        homeHost.detach()
        homeJob = false
        busy = false
    }

    private fun stopForPageError(stopBatch:Boolean=false) {
        // Keep the generation alive for a failed home read so its finally block
        // can record the error and hand off to the other meter. Explicit stops
        // invalidate the generation and never continue the batch.
        if (homeJob && busy && task?.isActive == true) {
            skipNextMeter = stopBatch
            task?.cancel()
        } else stop()
    }

    private fun persist(r: PowerRecord?) {
        val previous = readings
        if (r != null && other?.dorm == r.dorm) other = r
        else {
            record = r
            other = r?.dorm?.companionReading(previous)
        }
        val current = readings.map { it.dorm }.toSet()
        timings.keys.retainAll(current)
        failures.keys.toList().filterNot { it in current }.forEach { failures.remove(it) }
        // An unidentified visitor can view the current meter but must never restore
        // another visitor's room from a shared empty-user slot after restart.
        if (!canRemember) return
        CampusVault.save(ctx, storeKey, record?.packMeters(other))
        // Remove the previous version's unscoped single text reading on migration.
        prefs.edit().remove(owner).apply()
    }

    fun bind(dorm: Dorm) {
        require(dorm.valid())
        timing(dorm).retry.reset()
        if (readings.none { it.dorm == dorm }) persist(PowerRecord(dorm))
        start(restart=true, target=dorm)
    }

    fun bindFromHome(dorm:Dorm) {
        require(dorm.valid())
        stop()
        val previous = record?.dorm
        val selected = readings.firstOrNull { it.dorm == dorm } ?: PowerRecord(dorm)
        val partner = dorm.companionReading(readings)
        record = selected
        other = partner
        persist(selected)
        timings.clear()
        failures.clear()
        status = ""
        // A new room restarts the lifecycle effect. Do not mount the hidden
        // WebView until the previous effect has detached its window.
        if (previous == dorm) onHome(force=true)
    }

    fun chooseLighting(light:Dorm) {
        val ac = readings.firstOrNull { it.dorm.xzMeter()?.light == false } ?: return
        if (busy || light !in ac.dorm.xzMeter()!!.alternatives(ac.dorm)) return
        val selected = readings.firstOrNull { it.dorm == light } ?: PowerRecord(light)
        if (record?.dorm?.service == XZ_OTHER) {
            other = selected
            persist(ac)
        } else {
            record = selected
            other = ac
            persist(selected)
        }
        onHome(force=true, only=light)
    }

    fun forget() {
        stop()
        persist(null)
        activeDorm = null
        timings.clear()
        failures.clear()
        status = "已清除宿舍和余电记录。"
        manual = true
    }

    private fun flush() {
        val jar = cookies ?: return
        scope.launch(Dispatchers.IO) { jar.flush() }
    }

    fun dispose() {
        stop()
        homeRoot = null
        disposeBrowser()
        scope.cancel()
    }

    private fun disposeBrowser() {
        pendingVerification = false
        browser?.run {
            stopLoading()
            webViewClient = WebViewClient()
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
        browser = null
        cookies = null
    }

    fun logout() {
        forget()
        val old = prefs.getString(profileKey, null)
        if (browser != null || old != null) {
            val isolated = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            disposeBrowser()
            if (isolated && old != null) runCatching { ProfileStore.getInstance().deleteProfile(old) }
            prefs.edit().remove(profileKey).apply()
        }
        prefs.edit().remove("sso:$owner").apply()
        guestSso = false
        if (!canRemember) SchoolSession.clearGuest(ctx)
        revision++
        needsLogin = false
        status = "已退出一卡通并清除宿舍信息。"
    }

    fun schoolProfile(): String {
        return SchoolSession.profile(ctx,owner)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun view(): WebView {
        browser?.let { return it }
        val view = WebView(ctx)
        cookies = SchoolSession.attach(view,owner)
        cookies?.setAcceptCookie(true)
        configureCardViewport(view.settings)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false)
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame || schoolPage(request.url)) return false
                status = "请在校方页面选择其他登录方式，或从微信服务号进入。"
                return true
            }
            override fun onPageStarted(view: WebView,url: String, favicon: android.graphics.Bitmap?) {
                if (view !== browser) return
                failedPage = false
                cardUnauthorized = false
                loading = true
                host = Uri.parse(url).host.orEmpty()
            }
            override fun doUpdateVisitedHistory(view: WebView,url: String,isReload: Boolean) {
                host = Uri.parse(url).host.orEmpty()
                canBack = view.canGoBack()
            }
            override fun onPageFinished(view: WebView,url: String) {
                if (view !== browser) return
                loading = false
                canBack = view.canGoBack()
                flush()
                // A person can take longer than the normal polling window to complete SMS verification.
                if (pageResumed && inPowerPage && !failedPage && !manual && needsLogin && !busy &&
                    Uri.parse(url).host == "icard.njfu.edu.cn") start(fromSso = true)
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (currentPage(view, request)) {
                    failedPage = true
                    stopForPageError()
                    loading = false
                    status = "网络连接失败，未更新电量。"
                }
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (!currentPage(view, request)) return
                val issue = meterHttpIssue(response.statusCode) ?: return
                failedPage = true
                if (busy && issue.loginNeeded && request.url.host == "icard.njfu.edu.cn") {
                    // Let the running read try the same profile's existing CAS session once.
                    cardUnauthorized = true
                    loading = false
                    return
                }
                stopForPageError(response.statusCode in setOf(401,403,429))
                loading = false
                needsLogin = issue.loginNeeded
                status = issue.message
            }
        }
        // Give the responsive site a normal viewport even during a home-screen refresh.
        val display = ctx.resources.displayMetrics
        view.measure(exact(display.widthPixels),exact(display.heightPixels))
        view.layout(0,0,display.widthPixels,display.heightPixels)
        browser = view
        // Existing official icard cookies can be reused. Starting a new authentication
        // flow, especially MFA, is an explicit action rather than a foreground timer.
        view.loadUrl(ICARD_HOME)
        return view
    }

    private fun exact(px:Int) = android.view.View.MeasureSpec.makeMeasureSpec(px,android.view.View.MeasureSpec.EXACTLY)

    private fun currentPage(view:WebView, request:WebResourceRequest):Boolean =
        view === browser && (pageResumed || homeJob || busy) && request.isForMainFrame && (view.url == null ||
            view.url?.substringBefore('#') == request.url.toString().substringBefore('#'))

    fun enterHome(root:android.view.ViewGroup) { homeRoot = root }
    fun nextHomeCheck():Long {
        if (busy) return 5_000 // local check only, never queues another request
        if (needsLogin || record==null) return 300_000
        val now = System.currentTimeMillis()
        return readings.minOf { r -> timing(r.dorm).let { it.retry.waitMs(now,r.at,it.attempted) } }
            .coerceIn(1_000,900_000)
    }

    fun onHome(force:Boolean = false, only:Dorm? = null) {
        val now = System.currentTimeMillis()
        if (homeRoot?.isAttachedToWindow != true) return
        val due = readings.filter { r ->
            val clock = timing(r.dorm)
            (only == null || only == r.dorm) &&
                (force || clock.retry.waitMs(now,r.at,clock.attempted)==0L) &&
                homeMeterDue(true,busy,needsLogin,inPowerPage || browser?.parent != null,
                    force,now,clock.attempted,r.at)
        }
        val first = due.firstOrNull() ?: return
        val changed = activeDorm != null && activeDorm != first.dorm
        start(restart=force || other!=null || changed || failedPage, fromHome=true,
            target=first.dorm, next=due.getOrNull(1)?.dorm)
    }

    fun onHomeInactive() {
        homeRoot = null
        if (homeJob && !inPowerPage) {
            stop()
            browser?.onPause()
            status = "已暂停首页查询，返回首页后再刷新。"
        }
    }

    fun cancelHomeRead() {
        if (!homeJob || inPowerPage) return
        stop()
        browser?.onPause()
        status = "已停止本次刷新，保留上次确认的读数。"
    }

    private var manualSelection = false
    fun prepareManualSelection() {
        stop()
        manualSelection = true
    }

    fun open(power: Boolean) {
        if (browser == null && !SchoolSession.isolated()) { status = SchoolSession.UPDATE_WEBVIEW; return }
        pageResumed = true
        resumePageRead = false
        browser?.onResume()
        inPowerPage = power
        homeHost.detach()
        homeJob = false // the visible service now owns any in-flight reading
        if (power && manualSelection) {
            manualSelection=false
            pauseForManual()
            view().loadUrl(ICARD_HOME)
        } else if (!power) {
            stop()
            manual = true
            status = ""
            view().loadUrl(ICARD_HOME)
        } else if (!busy) {
            if (pendingVerification) start(fromSso = true)
            else if (needsLogin && host == "icard.njfu.edu.cn") signIn(true)
            else start(restart=other!=null)
        }
    }

    fun signIn(power: Boolean) {
        if (!SchoolSession.isolated()) { status = SchoolSession.UPDATE_WEBVIEW; return }
        stop()
        pendingVerification = false
        needsLogin = true
        status = "请在学校统一身份认证页面完成登录。"
        if (canRemember) prefs.edit().putBoolean("sso:$owner",true).apply() else guestSso = true
        view().loadUrl(cardSso)
        if (power) start(fromSso = true)
    }

    fun pauseForManual() {
        stop()
        manual = true
        status = "可手动选择宿舍，查到电量后点「记住当前宿舍」。"
    }

    fun start(restart: Boolean = false, capture: Boolean = false, fromSso: Boolean = false, fromHome:Boolean = false,
              target:Dorm? = null, next:Dorm? = null) {
        activeDorm = if (capture) null else target ?: record?.dorm
        // Existing pages have already been attached to an isolated profile by view().
        if (browser == null && !SchoolSession.isolated()) {
            if (fromHome) { lastAttempt = System.currentTimeMillis(); retry.failed(lastAttempt) }
            status = SchoolSession.UPDATE_WEBVIEW
            return
        }
        stop()
        val id = generation
        homeJob = fromHome
        skipNextMeter = false
        val saved = activeDorm
        manual = capture
        val existing = browser
        val page = view()
        page.onResume()
        if (fromHome && homeRoot?.let { homeHost.mount(it,page) } != true) {
            homeJob = false
            lastAttempt = System.currentTimeMillis()
            retry.failed(lastAttempt)
            status = "首页窗口尚未就绪，未更新读数；可在本页重新刷新。"
            return
        }
        if (restart && existing != null) {
            cardUnauthorized = false
            page.loadUrl(ICARD_HOME)
        }
        lastAttempt = System.currentTimeMillis()
        status = if (capture) "正在识别当前宿舍…" else "正在连接南林一卡通…"
        busy = true
        task = scope.launch {
            val mode = if (capture) "capture" else if (saved != null) "auto" else "learn"
            val progress = MeterProgress(fromHome,capture,fromSso)
            var stage = ""
            var verified = false
            val started = android.os.SystemClock.elapsedRealtime()
            val deadline = started + when { capture -> 3500L; fromHome -> if (saved?.xzMeter()!=null) 48_000L else 24_000L; else -> 90_000L }
            try {
                if (restart) delay(650)
                while (isActive && id == generation) {
                    delay(minOf(if (capture) 180L else 700L, deadline-android.os.SystemClock.elapsedRealtime()))
                    val remaining = deadline - android.os.SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    val url = Uri.parse(page.url.orEmpty())
                    val result = if (!cardUnauthorized && schoolPage(url) && url.host == "icard.njfu.edu.cn") {
                        val call = "($script)(" + (saved?.json()?.toString() ?: "null") + ",$id,'$mode',$meterReader)"
                        val raw = meterProbe(minOf(4000L,remaining)) { callback -> page.evaluateJavascript(call) { callback(it) } }
                        runCatching { JsonParser.parseString(raw ?: "null").asJsonObject }.getOrNull()
                    } else null
                    if (id != generation || browser !== page) return@launch
                    stage = when {
                        url.toString() != page.url.orEmpty() -> "redirect"
                        cardUnauthorized -> "unauthorized"
                        !schoolPage(url) -> "blank"
                        url.host == "icard.njfu.edu.cn" -> {
                            val step = result?.get("stage")?.asString ?: "blank"
                            if (loading && step == "login") "redirect" else step
                        }
                        loading -> "redirect"
                        url.host == "uia.njfu.edu.cn" && url.path?.startsWith("/authserver/") == true -> "verify"
                        url.host in setOf("open.weixin.qq.com","mp.weixin.qq.com") -> "verify"
                        else -> "redirect"
                    }
                    if (stage == "verify") pendingVerification = true
                    val step = progress.observe(stage, android.os.SystemClock.elapsedRealtime(),
                        hasCas = { SchoolSession.casHeader(cookies?.getCookie(SchoolSession.CAS)).isNotEmpty() },
                        optedIn = !fromHome && (if (canRemember) prefs.getBoolean("sso:$owner",false) else guestSso))
                    when (step) {
                        MeterStep.Reload -> {
                            status = "电费入口加载较慢，正在重新打开一次…"
                            page.loadUrl(ICARD_HOME)
                            continue
                        }
                        MeterStep.Stop -> break
                        MeterStep.ReuseSession -> {
                            cardUnauthorized = false
                            status = "正在复用校园登录状态…"
                            page.loadUrl(cardSso)
                            continue
                        }
                        MeterStep.RequireLogin -> {
                            needsLogin = true
                            status = if (!inPowerPage) "需要学校验证，点「去登录」即可继续，宿舍设置已保留。"
                                else if (stage == "verify") "请在当前学校页面完成身份验证，完成后将继续查询。"
                                else if (url.host == "uia.njfu.edu.cn") "请完成学校登录。个人设备可勾选学校提供的 7 天自动登录。"
                                else "需要学校验证。请点下方「统一认证登录」，原宿舍设置会保留。"
                            if (fromHome || page.parent == null || stage == "unauthorized") break
                            continue
                        }
                        MeterStep.Continue -> if (stage == "login" || stage == "verify") {
                            status = "正在确认一卡通登录状态…"
                            continue
                        }
                    }
                    if (stage in listOf("choose","opening","filling","fields","query","reading","picker")) {
                        needsLogin = false
                        pendingVerification = false
                    }
                    if (stage == "reading" && result != null) {
                        val fresh = PowerRecord.fromPage(result,saved,System.currentTimeMillis())
                        if (fresh != null) {
                            persist(fresh.withHistory(readings.firstOrNull { it.dorm == fresh.dorm }))
                            failures.remove(fresh.dorm)
                            activeDorm = fresh.dorm
                            verified = true; retry.reset()
                            flush()
                            status = "已更新 · " + fresh.readingLabel()
                        } else status = "宿舍信息不一致，未覆盖上次读数。"
                        return@launch
                    }
                    status = when (stage) {
                        "filling","picker" -> "正在回填已保存的宿舍…"
                        "opening" -> "正在进入缴电费…"
                        "choose" -> if (saved == null) "选择你的电费项目，输入房间后点「确认信息」。" else "正在匹配电费项目…"
                        "campus" -> "未能从已保存宿舍判断校区，请在电费页手动选择。"
                        "groups" -> "未找到与已保存宿舍匹配的楼栋分组，请在电费页手动选择。"
                        "fields" -> "请选择楼栋、填写房间并点「确认信息」。"
                        "mismatch" -> "当前页面与保存的宿舍不一致，未更新。"
                        "unchanged","query" -> "正在核对房间剩余电量…"
                        "unknown" -> "未识别电费项目，请确认当前页面。"
                        "redirect" -> "正在等待学校页面跳转…"
                        "blank" -> "正在等待一卡通页面响应…"
                        "waiting","outside" -> if (fromHome) "正在查找官方页面的宿舍电费入口…" else "正在加载一卡通…"
                        else -> if (needsLogin) "等待学校登录完成…" else "正在加载一卡通…"
                    }
                    if (stage == "mismatch" && !capture) break
                }
                if (id == generation && !needsLogin && stage != "mismatch") {
                    status = when {
                        capture -> "请在房间旁点「确认信息」，显示剩余电量后再记住。"
                        stage == "unchanged" -> "读数未变化，保留上次确认时间。"
                        stage == "campus" -> "未能从已保存宿舍判断校区，请在电费页手动选择。"
                        stage == "groups" -> "未找到与已保存宿舍匹配的楼栋分组，请在电费页手动选择。"
                        fromHome && stage in setOf("waiting","outside","blank","redirect","opening","") -> "一卡通页面响应超时，已保留上次读数，稍后自动重试。"
                        fromHome && stage in setOf("fields","picker","choose","unknown") -> "官方页面未匹配到已绑定房间或电费项目；未更新读数。"
                        fromHome && stage == "query" -> "官方页面未返回该房间的新读数；已保留上次结果。"
                        else -> "暂未获取新读数，请打开电费页检查。"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "本次未能读取电量，请打开电费页检查。"
            } finally {
                if (generation == id) {
                    if (fromHome && !verified && !needsLogin) {
                        val now = System.currentTimeMillis()
                        retry.failed(now)
                        if (skipNextMeter) readings.filter { it.dorm != saved }.forEach { timing(it.dorm).retry.failed(now) }
                    }
                    homeHost.detach(); busy = false; homeJob = false
                    if (fromHome && !pageResumed) {
                        page.onPause()
                        if (!verified && !needsLogin && saved != null && other!=null) failures[saved] = "本次未更新"
                        if (next != null && !needsLogin && !skipNextMeter) scope.launch {
                            yield()
                            if (generation == id && !pageResumed) onHome(force=true,only=next)
                        }
                    }
                }
            }
        }
    }

    fun pausePage() {
        pageResumed = false
        resumePageRead = busy && inPowerPage && !manual
        if (busy && !homeJob) {
            stop()
            status = if (needsLogin) "查询已暂停，返回后可继续学校验证。" else "已暂停页面查询。"
        }
        browser?.onPause()
    }

    fun resumePage() {
        pageResumed = true
        browser?.onResume()
        val restartRead = resumePageRead
        resumePageRead = false
        // Keep the existing document, including partially entered SMS/login forms.
        // Only resume a pending read; never repeat an explicit capture or launch SSO here.
        if (restartRead && inPowerPage && !busy) start(fromSso = true)
    }

    fun leave() {
        inPowerPage = false
        pageResumed = false
        resumePageRead = false
        flush()
        // Do not let a detached visible-page job hold the home refresh button for up to 90 s.
        if (busy && !homeJob) {
            stop()
            status = "已离开电费页，本次查询已停止。"
        }
        if (!homeJob) browser?.onPause()
    }
}
