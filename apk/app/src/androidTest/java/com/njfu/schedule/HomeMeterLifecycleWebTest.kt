package com.njfu.schedule

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A real foreground window with a synthetic, network-disabled WebView. No account or
 * cookie setup. Exercises the very same mount/scheduling/JS used by the home card,
 * without weakening the production MULTI_PROFILE requirement. */
@RunWith(AndroidJUnit4::class)
class HomeMeterLifecycleWebTest {
    @Test fun serviceLifecycleReturnsToTheExistingDocumentNotANewLogin() {
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            val calls = mutableListOf<String>()
            lateinit var release: () -> Unit
            activity.onActivity {
                release = observeMeterPage(it.lifecycle, { calls += "open" }, { calls += "pause" },
                    { calls += "resumeExisting" }, { calls += "close" })
            }
            activity.moveToState(Lifecycle.State.CREATED)
            activity.moveToState(Lifecycle.State.RESUMED)
            activity.onActivity { release() }
            activity.moveToState(Lifecycle.State.CREATED)
            activity.moveToState(Lifecycle.State.RESUMED)
            assertEquals(listOf("open","pause","resumeExisting","close"),calls)
        }
    }
    @Test fun foregroundMountReadsRenderedFakeMeterPausesAndRefreshesOnResume() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val step = ctx.assets.open("power.js").bufferedReader().use { it.readText() }
        val read = ctx.assets.open("power-reading.js").bufferedReader().use { it.readText() }
        val html = """<meta charset=utf-8><title>假样例区电费</title><h2>假样例区电费</h2>
          <div><span>楼栋</span><select id=b><option>请选择</option><option>测试楼</option></select></div>
          <div><span>房间号</span><input id=r><span onclick="lookup()">确认信息</span></div>
          <p id=v></p><button onclick="window.paid=true">立即缴费</button>
          <script>window.lookups=0;window.paid=false;function lookup(){
            window.lookups++; requestAnimationFrame(()=>requestAnimationFrame(()=>{
              document.querySelector('#v').textContent='房间当前剩余电量：'+window.lookups+'.00度'
            }));}</script>"""
        val dorm = Dorm("假样例区电费","测试楼","A-000").json()
        val first=CountDownLatch(1);val second=CountDownLatch(1);val leaves=AtomicInteger();val ticks=AtomicInteger()
        val mounted=AtomicInteger(); val evidence = mutableListOf<String>()
        lateinit var browser:WebView;lateinit var host:MeterWindowHost;lateinit var monitor:Job
        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            try {
                screen.onActivity { activity ->
                    val card=TextView(activity).apply { text="余额卡测试";setBackgroundColor(android.graphics.Color.WHITE) }
                    activity.setContentView(card)
                    val root=activity.findViewById<ViewGroup>(android.R.id.content)
                    host=MeterWindowHost()
                    browser=WebView(activity).apply {
                        settings.blockNetworkLoads=true; settings.allowFileAccess=false; settings.allowContentAccess=false
                        settings.domStorageEnabled=false;settings.javaScriptEnabled=true
                        loadDataWithBaseURL(ICARD_HOME,html,"text/html","UTF-8",null)
                    }
                    monitor=activity.lifecycleScope.launch {
                        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            var got=false;var active=true
                            visibleMeterLoop(enter={
                                assertTrue(host.mount(root,browser))
                                assertTrue(browser.isAttachedToWindow)
                                assertSame(card,root.getChildAt(root.childCount-1))
                                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                                    (browser.parent as View).importantForAccessibility)
                                mounted.incrementAndGet()
                            },tick={
                                ticks.incrementAndGet()
                                val round=mounted.get()
                                if(!got) browser.evaluateJavascript("($step)($dorm,$round,'auto',$read)") { raw ->
                                    if(active && !got) {
                                        val row=runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                                        if(row?.get("stage")?.asString=="reading"){
                                            got=true;evidence.add(row["value"].asString+" "+row["unit"].asString)
                                            if(round==1) first.countDown() else second.countDown()
                                        }
                                    }
                                }
                                1000L
                            },leave={active=false;host.detach();leaves.incrementAndGet()})
                        }
                    }
                }
                assertTrue("first foreground read",first.await(18,TimeUnit.SECONDS))
                screen.moveToState(Lifecycle.State.CREATED)
                val paused=ticks.get()
                Thread.sleep(1200)
                assertEquals(paused,ticks.get())
                assertEquals(1,leaves.get())
                screen.moveToState(Lifecycle.State.RESUMED)
                assertTrue("resume read",second.await(18,TimeUnit.SECONDS))
                screen.onActivity {
                    assertEquals(listOf("1.00 度","2.00 度"),evidence)
                    assertEquals(2,mounted.get())
                }
            } finally { screen.onActivity { monitor.cancel();host.detach();browser.destroy() } }
        }
    }
}
