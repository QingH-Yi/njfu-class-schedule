package com.njfu.schedule

import android.content.Context
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic DOM only. No student account or live electricity request is required. */
@RunWith(AndroidJUnit4::class)
class PowerWebTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = instrumentation.targetContext
    private val owner = "fixture-" + UUID.randomUUID()
    private val dorm = Dorm(BAIMA_SERVICE,"测试苑9幢","9-101")
    private lateinit var state: DormPower
    private lateinit var page: WebView
    private var scriptOnlyBrowser: WebView? = null

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun waitFor(condition: () -> Boolean) {
        repeat(150) {
            var ok = false
            main { ok = condition() }
            if (ok) return
            SystemClock.sleep(100)
        }
        val probe = js("({path:location.pathname, origin:location.origin, width:innerWidth, step:window.__njfuPowerStep})")
        fail("Timeout, status=" + state.status + ", fixture=" + probe)
    }
    private fun js(expression: String): String {
        val latch = CountDownLatch(1)
        var result = ""
        main { page.evaluateJavascript(expression) { result = it; latch.countDown() } }
        assertTrue(latch.await(4,TimeUnit.SECONDS))
        return result
    }
    private fun fixture(body: String, base: String = ICARD_HOME, scriptOnly: Boolean = false) {
        if (!scriptOnly) org.junit.Assume.assumeTrue("Requires WebView MULTI_PROFILE for isolated campus DOM fixtures", SchoolSession.isolated())
        // Script-only tests validate synthetic DOM structure/highlighting. They must never use an
        // account WebView, navigate to the base URL, load remote resources or persist state.
        val origin = if (scriptOnly) "https://offline-fixture." + android.net.Uri.parse(base).host + "/" else base
        val documentId = UUID.randomUUID().toString()
        main {
            page = if (!scriptOnly) state.view() else scriptOnlyBrowser ?: WebView(instrumentation.context).also {
                scriptOnlyBrowser = it
                it.settings.blockNetworkLoads = true
                it.settings.allowFileAccess = false
                it.settings.allowContentAccess = false
                it.settings.domStorageEnabled = false
                it.settings.javaScriptEnabled = true
                val exact = android.view.View.MeasureSpec.EXACTLY
                it.measure(android.view.View.MeasureSpec.makeMeasureSpec(800,exact),android.view.View.MeasureSpec.makeMeasureSpec(1200,exact))
                it.layout(0,0,800,1200)
            }
            page.stopLoading()
            page.settings.blockNetworkLoads = true
            page.loadDataWithBaseURL(origin, "<html data-qa='$documentId'><head><meta charset=utf-8></head><body>$body</body></html>",
                "text/html","UTF-8",origin)
        }
        for (i in 0..50) {
            if (js("document.documentElement?.dataset.qa === '$documentId' && !!document.getElementById('fixture')") == "true") {
                main { assertEquals(origin, page.url) }
                return
            }
            SystemClock.sleep(100)
        }
        fail("Fixture was not rendered")
    }

    @Before fun setup() = main { state = DormPower(ctx,owner) }
    @After fun teardown() = main { scriptOnlyBrowser?.destroy(); state.logout(); state.dispose() }

    @Test fun unsupportedProviderStopsBeforePowerLoginOrReading() {
        org.junit.Assume.assumeFalse("Legacy provider check", SchoolSession.isolated())
        main {
            state.open(power = false)
            assertEquals(SchoolSession.UPDATE_WEBVIEW, state.status)
            state.signIn(power = true)
            assertEquals(SchoolSession.UPDATE_WEBVIEW, state.status)
            state.start(capture = true)
            assertEquals(SchoolSession.UPDATE_WEBVIEW, state.status)
            assertNull(state.record)
            assertFalse(state.busy)
        }
    }

    /** Drive the actual Home job on a network-disabled, synthetic origin. The application still
     * constructs real service views only through SchoolSession.attach and MULTI_PROFILE. */
    private fun offlineHome(initial: String, afterReload: String, check: (()->Int) -> Unit) {
        val fakeOrigin = "https://offline-meter.invalid"
        val reloads = java.util.concurrent.atomic.AtomicInteger()
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { screen ->
            try {
                screen.onActivity { activity ->
                    state.dispose()
                    CampusVault.save(ctx,"room:$owner",PowerRecord(dorm,"21.00",1L).encode())
                    state = DormPower(ctx,owner)
                    page = object : WebView(activity) {
                        override fun getUrl() = ICARD_HOME
                        override fun loadUrl(url: String) {
                            kotlin.check(url == ICARD_HOME) { "Unexpected navigation in synthetic refresh" }
                            reloads.incrementAndGet()
                            loadDataWithBaseURL(fakeOrigin+"/plat/shouyeUser",afterReload,"text/html","UTF-8",null)
                        }
                        override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                            super.evaluateJavascript(script.replace("https://icard.njfu.edu.cn",fakeOrigin),resultCallback)
                        }
                    }
                    page.settings.apply {
                        blockNetworkLoads=true; allowFileAccess=false; allowContentAccess=false
                        javaScriptEnabled=true; domStorageEnabled=false
                    }
                    page.loadDataWithBaseURL(fakeOrigin+"/plat/shouyeUser",initial,"text/html","UTF-8",null)
                    state.javaClass.getDeclaredField("browser").apply { isAccessible=true }.set(state,page)
                    state.enterHome(activity.findViewById(android.R.id.content))
                    state.onHome()
                    assertTrue(state.busy)
                    assertTrue(page.isAttachedToWindow)
                }
                check { reloads.get() }
            } finally {
                main { state.onHomeInactive(); state.logout() }
            }
        }
    }

    @Test fun homeRecoversFromStalledShellByReloadingOnceAndReadingBoundRoom() {
        offlineHome("<div>加载中</div>", "<p>如遇问题可尝试重新登录</p>"+form("76.25")) { reloads ->
            waitFor { !state.busy }
            main {
                assertEquals(state.status,"76.25",state.record?.value)
                assertTrue(state.record!!.at > 1L)
                assertFalse(state.needsLogin)
                assertFalse(page.isAttachedToWindow)
            }
            assertEquals(1,reloads())
            assertEquals("true",js("queries===1 && !paid && amount.value===''"))
        }
    }

    @Test fun homeDoesNotRepeatVerificationOrEraseAnExistingReading() {
        offlineHome("<div>请输入短信验证码<input autocomplete=one-time-code></div>", "unexpected") { reloads ->
            waitFor { !state.busy }
            main {
                assertTrue(state.needsLogin)
                assertEquals("21.00",state.record?.value)
                assertEquals(1L,state.record?.at)
                state.onHome(force=true)
                assertFalse(state.busy)
                state.open(power=true)
                assertTrue(state.busy)
                assertTrue(state.needsLogin)
                state.pausePage()
                state.resumePage()
                state.leave()
                assertFalse(state.busy)
            }
            assertEquals(0,reloads())
            assertEquals("true",js("document.querySelector('input').value===''"))
        }
    }

    @Test fun homeCanBeStoppedAndRefreshedWithoutWaitingForAStalledRead() {
        offlineHome("<div>加载中</div>",form("12.50")) { reloads ->
            main {
                state.cancelHomeRead()
                assertFalse(state.busy)
                assertFalse(page.isAttachedToWindow)
                assertEquals(1L,state.record?.at)
                state.onHome(force=true)
                assertTrue(state.busy)
            }
            waitFor { !state.busy }
            main { assertEquals(state.status,"12.50",state.record?.value) }
            assertEquals(1,reloads())
        }
    }
    @Test fun homeworkImportKeepsPendingOnlyAndIgnoresLoginPages() {
        val script = ctx.assets.open("study.js").bufferedReader().use { it.readText() }
        for (platform in listOf(StudyPortal.Chaoxing)) {
            fixture("""<h2 id=fixture>作业</h2>
                <div><h3>土壤学作业</h3><span>未完成</span></div>
                <div><h3>已完成任务</h3><span>已提交</span></div>""", platform.address, scriptOnly=true)
            val action = "($script)('" + platform.key + "')"
            assertEquals(listOf("土壤学作业"),AssignmentList.fromPage(js(action))?.titles)
            js("document.body.innerHTML='<input type=password>登录'")
            assertNull(AssignmentList.fromPage(js(action)))
        }
    }

    @Test fun academicMenusHighlightWithoutActivatingOrSubmitting() {
        val script = ctx.assets.open("study.js").bufferedReader().use { it.readText() }
        fixture("""<div id=fixture>
          <a href="#" onclick="window.chosen='evaluation'">学生评教</a>
          <a href="#" onclick="window.chosen='enrollment'">网上选课</a>
          <button onclick="window.sent=true">提交</button></div>""", StudyPortal.Enrollment.address, scriptOnly=true)
        for (platform in listOf(StudyPortal.Evaluation,StudyPortal.Enrollment)) {
            assertEquals("true",js("($script)('" + platform.key + "')"))
            assertEquals("false",js("!!window.chosen"))
            assertEquals("true",js("!!document.querySelectorAll('#fixture a')[" + (if(platform==StudyPortal.Evaluation) 0 else 1) + "].style.outline"))
            assertEquals("false",js("!!window.sent"))
        }
    }

    @Test fun academicPreviewShowsOnlyResultColumnsAndRejectsLoginOrOtherPages() {
        val script = ctx.assets.open("academic-preview.js").bufferedReader().use { it.readText() }
        fun preview(kind:String,path:String) = js("""((location,document) => ($script)('$kind'))(
            {origin:'https://jwxt.njfu.edu.cn'},
            {location:{pathname:'$path'},querySelector:q=>document.querySelector(q),querySelectorAll:q=>document.querySelectorAll(q)})""")
        val exam = "/jsxsd/xsks/xsksap_list"
        val selection = "/jsxsd/xkgl/loadXsxkjgList"
        fixture("""<table id=fixture><tr><th>姓名</th><th>课程名称</th><th>考试时间</th><th>考场</th></tr>
            <tr><td>PRIVATE</td><td>测试科目</td><td>2027-01-07</td><td>示例教室</td></tr></table>""",
            StudyPortal.ExamWeb.address,scriptOnly=true)
        assertEquals("null",js("($script)('exams')"))
        assertEquals("null",preview("selection",exam))
        val result = preview("exams",exam)
        assertFalse(result.contains("PRIVATE"))
        assertEquals("示例教室", readAcademicReport(result)!!.rows.single()["考场"])
        fixture("""<div id=fixture class=layui-table-view>
            <div class=layui-table-header><table><tr><th>课程名</th><th>选课状态</th><th>学号</th></tr></table></div>
            <div class=layui-table-main><table><tr><td>示例课程</td><td>待审</td><td>PRIVATE</td></tr></table></div></div>""",
            StudyPortal.SelectionWeb.address,scriptOnly=true)
        val second = preview("selection",selection)
        assertFalse(second.contains("PRIVATE"))
        assertEquals("待审",readAcademicReport(second)!!.rows.single()["选课状态"])
        js("document.querySelector('th').innerText='课程号/课程名称'")
        val combined = preview("selection",selection)
        assertEquals("示例课程",readAcademicReport(combined)!!.rows.single()["课程名称"])
        assertFalse(combined.contains("PRIVATE"))
        js("document.body.insertAdjacentHTML('afterbegin','<input type=password>')")
        assertEquals("null",preview("selection",selection))
    }

    @Test fun academicPageFeedbackIsOnlyCountsAndRejectsOtherOrigins() {
        val script = ctx.assets.open("academic-structure.js").bufferedReader().use { it.readText() }
        fixture("""<div id=fixture class=layui-table-view><form><input value='TEST-INPUT'></form>
            <table data-url='TEST-URL'><tr><th>TEST-NAME</th></tr><tr><td>TEST-COURSE</td></tr></table>
            </div>""", StudyPortal.ExamWeb.address, scriptOnly=true)
        // The real fixture origin is deliberately not the school; no shared host storage is used.
        assertEquals("null", js("($script)()"))
        // Supply a synthetic origin lexically to exercise the positive path on a real Android DOM.
        assertEquals("[1,1,1,0,0,1,1,1]",
            js("((location) => ($script)())({origin:'https://jwxt.njfu.edu.cn'})"))
    }

    private fun form(reading: String, selected: Boolean = false) = """
        <div id=fixture>
          <h2>$BAIMA_SERVICE</h2>
          <div><span>选 择 楼 栋</span><select id=block>
           <option>请选择</option><option ${if(selected) "selected" else ""}>测试苑9幢</option></select></div>
          <div><span>房　间</span><input id=room value="${if(selected) "9-101" else ""}">
           <span onclick="window.queries++; document.getElementById('value').innerText='信息: 房间当前剩余电量$reading 度'">确认信息</span></div>
          <div><span>信 息</span><span id=value>${if(selected) "信息：房间当前剩余电量$reading 度" else ""}</span></div>
          <div>缴费人</div><input id=amount placeholder="请输入缴费金额">
          <div>应缴费用 ¥0.00</div><button onclick="window.paid=true">立即缴费</button>
        </div>
        <script>window.queries=0;window.paid=false;</script>
    """.trimIndent()

    @Test fun remembersAfterRestartAndDoesNotTouchPayment() {
        fixture(form("76.50",true))
        main { state.start(capture = true) }
        waitFor { state.record?.value == "76.50" }
        assertEquals(dorm, state.record?.dorm)
        main {
            state.dispose()
            state = DormPower(ctx,owner)
        }
        assertEquals("76.50", state.record?.value)
        fixture(form("0.00"))
        main { state.start() }
        waitFor { !state.busy }
        assertEquals("0.00", state.record?.value)
        assertEquals("true",js("block.value==='测试苑9幢' && room.value==='9-101' && queries===1 && !paid && amount.value===''"))
    }

    @Test fun homeLoadsMenuThenPickerAndReadsNegativeBalance() {
        main {
            CampusVault.save(ctx,"room:$owner",PowerRecord(dorm).encode())
            state.dispose()
            state = DormPower(ctx,owner)
        }
        fixture("""
            <div id=fixture><div id=entry onclick="this.innerText='$BAIMA_SERVICE';this.onclick=function(){this.remove();document.getElementById('details').style.display='block'}">缴电费</div></div>
            <div id=details style="display:none">
                <h2>$BAIMA_SERVICE</h2>
                <div onclick="document.getElementById('popup').style.display='block'"><span>选择楼栋</span><span id=pick>请选择</span></div>
                <div class="van-popup" id=popup style="display:none">
                    <div onclick="document.getElementById('pick').innerText=this.innerText;document.getElementById('popup').style.display='none'">测试苑9幢</div>
                </div>
                <div><span>房间</span><input id=room><span onclick="document.getElementById('msg').innerText='房间当前剩余电量-1.25度'">确认信息</span></div>
                <span id=msg></span>
                <button onclick="window.paid=true">立即缴费</button>
            </div>
        """.trimIndent())
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { screen ->
            screen.onActivity { state.enterHome(it.findViewById(android.R.id.content)); state.onHome() }
            waitFor { state.record?.value == "-1.25" }
            assertEquals("false", js("!!window.paid"))
            main { state.onHomeInactive() }
        }
    }

    @Test fun expiredSessionKeepsLastReadingAndNeverFillsLoginFields() {
        fixture(form("23.40", true))
        main { state.start(capture = true) }
        waitFor { state.record != null }
        fixture("<div id=fixture>欢迎登录移动服务平台<input type=password></div>")
        main { state.start() }
        waitFor { state.needsLogin && !state.busy }
        assertEquals("23.40",state.record?.value)
        assertEquals("true",js("document.querySelector('input').value===''"))
    }

    @Test fun wrongServiceAndCardBalanceCannotReplaceConfirmedPower() {
        fixture(form("34.50",true))
        main { state.start(capture = true) }
        waitFor { state.record != null }
        val original = state.record
        fixture(form("86.00",true).replace(BAIMA_SERVICE,"其他校区电费"))
        main { state.start() }
        waitFor { !state.busy }
        assertEquals(original,state.record)
        assertEquals("0",js("queries"))
        fixture(form("12.00",true).replace("房间当前剩余电量", "一卡通余额").replace("12.00 度","12.00 元"))
        main { state.start(capture = true) }
        waitFor { !state.busy }
        assertEquals(original, state.record)
        assertEquals("false",js("paid"))
    }

    @Test fun logoutRemovesBindingAndAnotherOwnerNeverSeesIt() {
        fixture(form("99.25",true))
        main { state.start(capture = true) }
        waitFor { state.record != null }
        main {
            val other = DormPower(ctx,owner + "-other")
            assertNull(other.record)
            other.dispose()
            state.logout()
            state.dispose()
            state = DormPower(ctx,owner)
            assertNull(state.record)
        }
    }
}
