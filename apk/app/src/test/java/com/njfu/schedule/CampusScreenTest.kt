package com.njfu.schedule

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CampusScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun homeAndTimetableAreReachableAndRemovedServicesAreAbsent() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.showTutorial = false
        Repository.checkUpdate = false
        Repository.saveSchedule(Schedule())
        ui.setContent { ScheduleApp(mutableStateOf(0), startOnHome=true) }
        listOf("课程评教","网上选课","找空教室","校园地图","宿舍电费余额","学习通 · 待交作业").forEach {
            ui.onNodeWithText(it).performScrollTo().assertExists()
        }
        ui.onNodeWithText("智慧职教", substring=true).assertDoesNotExist()
        ui.onNodeWithText("宿舍热水").assertDoesNotExist()
        ui.onNodeWithText("学生考勤").assertDoesNotExist()
        ui.onNodeWithTag("nav-Timetable").performClick()
        ui.onNodeWithContentDescription("切换校区").assertExists()
        ui.onNodeWithTag("nav-Home").performClick()
        ui.onNodeWithText("下一节课").assertDoesNotExist()
        ui.onNodeWithText("本周课表").assertExists()
        ui.onNodeWithText("导入第一张课表").assertExists()
    }

    private fun showEmptyHome() {
        Repository.init(ApplicationProvider.getApplicationContext<Context>())
        Repository.showTutorial = false
        Repository.checkUpdate = false
        Repository.autoUpdate = false
        Repository.saveSchedule(Schedule())
        ui.setContent { ScheduleApp(mutableStateOf(0), startOnHome = true) }
    }

    @Test fun savedAccountCanReauthenticateWithoutSigningOutOrClearingDorm() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        CampusSession.rememberLogin(ctx,CampusLogin("sample-213","fixture-password"))
        try {
            showEmptyHome()
            ui.onNodeWithTag("nav-Assistant").performClick()
            ui.onNodeWithText("校园账号").performClick()
            ui.onNodeWithText("用已保存的账号重新登录").performScrollTo().assertIsEnabled()
            ui.onNodeWithText("重新输入密码").performScrollTo().performClick()
            ui.onNodeWithText("统一身份认证密码").performScrollTo().assertExists()
            ui.onNodeWithText("登录并继续").assertIsNotEnabled()
        } finally { CampusSession.resetSettings(ctx) }
    }

    @Test fun boundMeterRefreshesInPlaceOnlyBindingOrExpiredSessionNavigates() {
        val bound = mutableStateOf(true)
        val expired = mutableStateOf(false)
        val busy = mutableStateOf(false)
        var refresh = 0
        var navigate = 0
        ui.setContent { HomeMeterHeader(appColors(false,0,180), bound.value, expired.value, busy.value,
            onRefresh = { refresh++ }, onBindOrLogin = { navigate++ }) }
        ui.onNodeWithText("刷新余额").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(1,refresh); org.junit.Assert.assertEquals(0,navigate); busy.value = true }
        ui.onNodeWithText("刷新中").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(1,refresh); org.junit.Assert.assertEquals(0,navigate); busy.value=false;expired.value=true }
        ui.onNodeWithText("去登录").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(1,navigate);expired.value=false;bound.value=false }
        ui.onNodeWithText("绑定宿舍").performClick()
        ui.runOnIdle { org.junit.Assert.assertEquals(2,navigate);org.junit.Assert.assertEquals(1,refresh) }
    }

    @Test fun splitMeterCardSeparatesZeroEnergyFromAnUnconfirmedSecondReading() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val power = DormPower(ctx,"")
        val save = power.javaClass.getDeclaredMethod("persist",PowerRecord::class.java).apply { isAccessible=true }
        val ac = Dorm(XZ_OTHER,"01栋空调","301")
        save.invoke(power,PowerRecord(ac,"0.00",10,fee="-0.40"))
        ui.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalPower provides power) {
                PowerReading(appColors(false,0,180))
            }
        }
        ui.onNodeWithText("照明剩余电量").assertIsDisplayed()
        ui.onNodeWithText("空调剩余电量").assertIsDisplayed()
        ui.onNodeWithText("等待首次查询").assertIsDisplayed()
        ui.onNodeWithText("0.00 度").assertIsDisplayed()
        ui.runOnIdle { save.invoke(power,PowerRecord(ac.copy(building="01栋照明"),"42.30",11)) }
        ui.onNodeWithText("42.30 度").assertIsDisplayed()
        ui.onNodeWithText("0.00 度").assertIsDisplayed()
        ui.onNodeWithText("等待首次查询").assertDoesNotExist()
        ui.runOnIdle { save.invoke(power,PowerRecord(Dorm(XZ_STUDENT_LIGHT,"学生公寓10幢","301"),"32.10",20)) }
        ui.onNodeWithText("新庄 · 学生公寓10幢 · 301").assertIsDisplayed()
        ui.onNodeWithText("0.00 度").assertDoesNotExist()
        ui.onNodeWithText("42.30 度").assertDoesNotExist()
        ui.runOnIdle { power.forget(); power.dispose() }
        assertTrue(power.readings.isEmpty())
    }

    @Test fun homeAndToolPickerCanSelectBothMetersWithoutErasingOnCancel() {
        showEmptyHome()
        ui.onNodeWithText("选择宿舍").performScrollTo().performClick()
        ui.onNodeWithText("选择楼栋").performScrollTo().performClick()
        ui.onNodeWithText("10栋").performScrollTo().performClick()
        ui.onNodeWithText("首页同时显示照明和空调",substring=true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("绑定宿舍").assertExists()
        ui.onNodeWithTag("nav-Tools").performClick()
        ui.onNodeWithText("查电费").performScrollTo().performClick()
        ui.onNodeWithText("选择楼栋").assertExists()
        ui.onNodeWithText("取消").performClick()
    }

    @Test fun gradesAreAnIndependentDestinationWithFourOfflineStates() {
        showEmptyHome()
        ui.onNodeWithTag("nav-Grades").performClick()
        ui.onNodeWithTag("campusComposer").assertDoesNotExist()
        listOf("课程成绩", "等级考试", "考试安排", "选课结果").forEach { title ->
            ui.onNodeWithText(title).performScrollTo().performClick()
            ui.onNodeWithText("登录校园账号后查看" + title + "。").assertIsDisplayed()
        }
        ui.onNodeWithText("登录校园账号").performClick()
        ui.onNodeWithText("南林统一身份认证").assertExists()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("登录校园账号后查看选课结果。").assertIsDisplayed()

        ui.onNodeWithTag("nav-Tools").performClick()
        ui.onNodeWithText("智慧职教", substring = true).assertDoesNotExist()
        ui.onNodeWithText("课程成绩").performScrollTo().performClick()
        ui.onNodeWithText("登录校园账号后查看课程成绩。").assertIsDisplayed()
    }

    @Test fun assistantComposerIsAboveNavigationAndHandlesButtonAndImeSend() {
        showEmptyHome()
        ui.onNodeWithTag("nav-Assistant").performClick()
        val composer = ui.onNodeWithTag("campusComposer")
        val question = ui.onNodeWithTag("campusQuestion")
        val send = ui.onNodeWithContentDescription("发送")
        val nav = ui.onNodeWithTag("nav-Assistant")
        composer.assertIsDisplayed()
        question.assertIsDisplayed()
        send.assertIsDisplayed().assertIsNotEnabled()
        val row = composer.fetchSemanticsNode().boundsInRoot
        assertTrue("输入框和底栏不能重叠", row.height > 0 && row.bottom <= nav.fetchSemanticsNode().boundsInRoot.top)
        question.performTextInput("今天有什么课")
        send.assertIsEnabled().performClick()
        ui.onNodeWithText("今天有什么课").assertExists()
        ui.onNodeWithText("本机还没有课程", substring = true).assertExists()
        send.assertIsNotEnabled()
        question.performTextInput("后天有什么课")
        question.performImeAction()
        ui.onNodeWithText("后天有什么课").assertExists()
        send.assertIsNotEnabled()
    }
    @Test fun serviceEntryAndLoginReturn() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.showTutorial = false
        Repository.checkUpdate = false
        Repository.saveSchedule(Schedule())
        ui.setContent { ScheduleApp(mutableStateOf(0)) }
        ui.onNodeWithTag("nav-Assistant").performClick()
        ui.onNodeWithText("查外卖").assertDoesNotExist()
        ui.onNodeWithText("校园地图").assertExists()
        ui.onNodeWithText("明天有什么课").performScrollTo().performClick()
        ui.onNodeWithText("本机还没有课程", substring = true).assertExists()
        ui.onNodeWithText("找空教室").performScrollTo().performClick()
        ui.onNodeWithText("白马").performClick()
        ui.onNodeWithText("5–6").performClick()
        ui.onNodeWithText("查询空教室").performScrollTo().performClick()
        ui.onNodeWithText("南林统一身份认证").assertExists()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("5–6").assertIsSelected()
        ui.onNodeWithText("白马").assertIsSelected()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("查电费").performScrollTo().performClick()
        ui.onNodeWithText("近 7 天").assertDoesNotExist()
        ui.onNodeWithText("缴费记录").performScrollTo().performClick()
        ui.onNodeWithText("近 7 天").performScrollTo().performClick()
        ui.onNodeWithText("查询缴费记录").performScrollTo().performClick()
        ui.onNodeWithText("南林统一身份认证").assertExists()
    }
}
