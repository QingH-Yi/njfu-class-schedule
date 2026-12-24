package com.njfu.schedule

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CardLoginLayoutTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Test fun keyboardLeavesRoomToScrollToTheLoginButton() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("campusSynthetic")=="true")
        val ctx=ui.activity
        lateinit var web:WebView
        lateinit var session:DormPower
        fun script(expression:String):String {
            val latch=CountDownLatch(1)
            var value=""
            inst.runOnMainSync { web.evaluateJavascript(expression) { value=it; latch.countDown() } }
            assertTrue(latch.await(4,TimeUnit.SECONDS))
            return value
        }
        ui.runOnUiThread {
            ctx.enableEdgeToEdge()
            ctx.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            session=DormPower(ctx,"qa-card-layout")
            session.javaClass.getDeclaredMethod("setNeedsLogin",Boolean::class.javaPrimitiveType)
                .apply { isAccessible=true }.invoke(session,true)
            web=WebView(ctx).apply {
                settings.blockNetworkLoads=true
                settings.allowContentAccess=false
                settings.allowFileAccess=false
                settings.javaScriptEnabled=true
                configureCardViewport(settings)
                loadDataWithBaseURL("https://offline-fixture.invalid/","""
                    <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                    <style>body{font:16px sans-serif;background:#f2f5f8;color:#172643;padding:26px 12px}
                    input,button{font:inherit;display:block;width:100%;height:44px;margin:12px 0 18px;
                    border:1px solid #bbc6d4;border-radius:8px;box-sizing:border-box;padding:0 10px}
                    button{background:#19468c;color:white}</style>
                    <h2>模拟统一身份认证</h2><p>离线测试页面</p>
                    账号<input id=student placeholder="测试账号">
                    密码<input id=pwd type=password placeholder="测试密码">
                    <button id=submit>登录</button><div style="height:100px"></div>
                """.trimIndent(),"text/html","UTF-8",null)
            }
        }
        try {
            ui.setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().testTag("viewport")) {
                            Text("查电费",Modifier.padding(12.dp))
                            CardBrowserLayout(session,true,appColors(androidx.compose.foundation.isSystemInDarkTheme(),0,210),web,null,{}, {}, {})
                        }
                    }
                }
            }
            val pane=ui.onNodeWithTag("card-web")
            val toolbar=ui.onNodeWithTag("card-toolbar")
            ui.waitUntil(6000) { script("!!document.getElementById('pwd')")=="true" }
            val before=pane.fetchSemanticsNode().boundsInRoot
            assertTrue(before.top >= toolbar.fetchSemanticsNode().boundsInRoot.bottom)
            assertTrue(before.height > ctx.resources.displayMetrics.heightPixels * .50f)
            ui.onNodeWithTag("card-controls").assertDoesNotExist()
            assertEquals("true",script("document.documentElement.scrollWidth <= innerWidth"))
            fun capture(label:String) {
                SystemClock.sleep(350)
                val snap=inst.uiAutomation.takeScreenshot()
                File(ctx.cacheDir,"qa-card-"+label+".png").outputStream().use {
                    snap.compress(Bitmap.CompressFormat.PNG,100,it)
                }
                snap.recycle()
            }
            capture("login")
            val tap=script("student.getBoundingClientRect().top + 20").toFloat()
            val ratio=before.width / script("innerWidth").toFloat()
            pane.performTouchInput { click(Offset(center.x,tap*ratio)) }
            ui.waitUntil(7000) { ui.onAllNodesWithTag("card-toolbar").fetchSemanticsNodes().isEmpty() }
            SystemClock.sleep(450)
            val after=pane.fetchSemanticsNode().boundsInRoot
            assertTrue("WebView did not resize for IME",after.height in 140f..before.height)
            assertEquals("true",script("document.activeElement===student"))
            script("submit.scrollIntoView({block:'end'})")
            SystemClock.sleep(300)
            assertEquals("true",script("submit.getBoundingClientRect().bottom<=innerHeight+1 && submit.getBoundingClientRect().top>=0"))
            capture("ime")
            android.util.Log.i("CampusJourney","Card viewport before/after IME: "+before.height+"/"+after.height)
            inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(6000) { ui.onAllNodesWithTag("card-toolbar").fetchSemanticsNodes().isNotEmpty() }
            ui.runOnIdle {
                session.javaClass.getDeclaredMethod("setNeedsLogin",Boolean::class.javaPrimitiveType)
                    .apply { isAccessible=true }.invoke(session,false)
            }
            val footer = ui.onNodeWithTag("card-controls")
            footer.assertIsDisplayed()
            assertTrue(footer.fetchSemanticsNode().boundsInRoot.top >= pane.fetchSemanticsNode().boundsInRoot.bottom)
            ui.onNodeWithText("记住当前宿舍").assertIsDisplayed()
            ui.onNodeWithContentDescription("一卡通更多操作").performClick()
            ui.onNodeWithText("我的宿舍").assertIsDisplayed()
            ui.onNodeWithText("缴费记录").assertIsDisplayed()
        } finally {
            ui.runOnUiThread { session.dispose(); (web.parent as? android.view.ViewGroup)?.removeView(web);web.destroy() }
        }
    }
}
