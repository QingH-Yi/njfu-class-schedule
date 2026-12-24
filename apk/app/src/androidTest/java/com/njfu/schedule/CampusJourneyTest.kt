package com.njfu.schedule

import android.os.Build
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in on a disposable emulator only. Render the shipped app and use the real
 * Chaquopy bridge, encrypted storage, tool registry, session exchange and parsers. */
@RunWith(AndroidJUnit4::class)
class CampusJourneyTest {
    @get:Rule val ui = createComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private fun deviceOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("campusSynthetic")=="true" &&
            (Build.HARDWARE=="ranchu" || Build.MODEL.contains("sdk_gphone")))
        Repository.init(ctx)
        assumeTrue(Repository.user.isBlank() && !Repository.hasCredentials())
        Repository.showTutorial=false
        Repository.checkUpdate=false
    }
    private fun tagged(id:String) = ui.onNodeWithTag(id)
    private fun text(value:String) = ui.onNodeWithText(value)
    private fun waitText(value:String) {
        ui.waitUntil(16000) { ui.onAllNodesWithText(value,substring=true).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun screen() = ui.setContent { ScheduleApp(mutableStateOf(0), startOnHome=true) }

    @Test fun assistantStartsAtTheFirstShortcut() {
        deviceOnly()
        screen()
        tagged("nav-Assistant").performClick()
        text("查电费").assertIsDisplayed()
        tagged("campusComposer").assertIsDisplayed()
    }

    @Test fun signInOnceReadAllTabsKeepLastGoodDataAndUseEmbeddedMcp() {
        deviceOnly()
        val user = "qa-flow-" + System.nanoTime()
        if (!Python.isStarted()) Python.start(AndroidPlatform(ctx.applicationContext))
        val bi = Python.getInstance().getModule("builtins")
        val ns = bi.callAttr("dict")
        fun py(code:String) { bi.callAttr("exec",code,ns) }
        fun events() = bi.callAttr("eval","','.join(events)",ns).toString()
        try {
            py(inst.context.assets.open("campus-fixture.txt").bufferedReader().use { it.readText() })
            screen()
            tagged("nav-Grades").performClick()
            val list=tagged("academic-list")
            fun show(label:String) {
                list.performScrollToNode(hasText(label,substring=true))
                ui.onNodeWithText(label,substring=true).assertIsDisplayed()
            }
            fun tab(label:String) {
                list.performScrollToIndex(0)
                text(label).performClick()
            }
            tab("考试安排")
            show("登录校园账号后查看考试安排")
            text("登录校园账号").performClick()
            waitText("南林统一身份认证")
            ui.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextInput(user)
            ui.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextInput("fixture-only")
            text("登录并继续").performScrollTo().performClick()
            waitText("短信验证码")
            ui.onNode(hasSetTextAction()).performScrollTo().performTextInput("123456")
            text("验证并登录").performScrollTo().performClick()
            waitText("教务学期")
            show("模拟考试甲")
            show("考场  测试楼301")
            list.performScrollToIndex(0)
            // Simulate an unavailable endpoint, but during the 60-second window an
            // already confirmed result must be reused without reaching that endpoint.
            val examRead = events()
            py("failure='E1'")
            ui.onNodeWithContentDescription("刷新考试安排").performClick()
            show("未再次访问教务")
            text("验证校园账号并继续").assertDoesNotExist()
            show("模拟考试甲")
            show("考场  测试楼301")
            assertEquals("Immediate exam refresh must not touch Chaquopy school routes", examRead, events())
            py("failure=''")
            tab("选课结果")
            waitText("教务学期")
            show("秋季测试课程2")
            show("待审核")
            val autumnRead = events()
            list.performScrollToIndex(0)
            text("切换学期 · 教务默认").performClick()
            text("2026-2027-2").performClick()
            waitText("教务学期 2026-2027-2")
            show("春季测试课程1")
            val springRead = events()
            assertNotEquals("Explicit semester must query separately from the default", autumnRead, springRead)
            list.performScrollToIndex(0)
            py("failure='S2'")
            ui.onNodeWithContentDescription("刷新选课结果").performClick()
            show("未再次访问教务")
            show("春季测试课程2")
            assertEquals("Immediate refresh of explicit semester must not issue another query", springRead, events())
            py("failure=''")
            tab("课程成绩")
            waitText("加权绩点  3.50")
            show("模拟成绩甲")
            tab("等级考试")
            waitText("模拟等级考试")
            tagged("nav-Assistant").performClick()
            fun ask(question:String,reply:String) {
                tagged("campusQuestion").performTextInput(question)
                ui.onNodeWithContentDescription("发送").performClick()
                waitText(reply)
            }
            ask("考试安排","模拟考试甲")
            ask("成绩","模拟成绩甲")
            ask("选课结果","秋季测试课程2")
            assertEquals(1,events().split(",").count { it=="password" })
            assertEquals(1,events().split(",").count { it=="sms" })
            assertEquals(1,events().split(",").count { it=="verify" })
            // The immediate refreshes deliberately never exercised the forced
            // SSO-error/renewal path; the exact route snapshots above prove that.
            Log.i("CampusJourney","Verified routes: "+events())
            text("校园账号").performClick()
            text("退出校园账号并清除宿舍信息").performScrollTo().performClick()
            waitText("已清除助手登录状态")
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("模拟成绩甲",substring=true).assertDoesNotExist()
        } catch (e: Throwable) {
            Log.e("CampusJourney","Failed after "+events())
            throw e
        } finally {
            py("scope.close()")
            ui.runOnIdle {
                if (Repository.user==user) {
                    CampusSession.resetSettings(ctx)
                    Repository.user=""
                }
            }
        }
    }
}
