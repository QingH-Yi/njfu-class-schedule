package com.njfu.schedule

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AcademicLayoutTest {
    @get:Rule val ui = createComposeRule()

    @Test fun examRefreshAfterVerificationRetainsSelectedTabAndDoesNotShowAnotherLogin() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        Repository.init(ctx)
        CampusSession.resetSettings(ctx)
        Repository.user="fixture-exam"; Repository.pass="example"; Repository.savedPass=true
        var revision by mutableIntStateOf(0)
        var ms = 0L
        val gate = AcademicReadGate(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate)) { ms }
        val requests = mutableListOf<String>()
        val run: CampusCall = { _,_,req ->
            requests += req["kind"].asString
            if (requests.size <= 2) "REAUTH:登录已过期。诊断码 E1。"
            else """{"items":[{"课程名称":"合成考试","考场":"测试楼"}],"date":"2026-12-23","exams":"1"}"""
        }
        try {
            ui.setContent {
                MaterialTheme {
                    AcademicScreen(appColors(false,0,210),java.time.LocalDate.of(2026,12,23),"exams",revision,
                        Modifier.size(350.dp,620.dp),{},{
                            CampusSession.rememberLogin(ctx,CampusLogin("fixture-exam","example"));revision++
                        },{},run,gate)
                }
            }
            val list = ui.onNodeWithTag("academic-list")
            list.performScrollToNode(hasText("验证校园账号并继续"))
            ui.onNodeWithText("验证校园账号并继续").performClick()
            ui.onNodeWithText("验证校园账号并继续").assertDoesNotExist()
            list.performScrollToNode(hasText("当前服务仍未接受登录",substring=true))
            list.performScrollToIndex(0)
            ms += 30_000L
            ui.onNodeWithContentDescription("刷新考试安排").performClick()
            list.performScrollToNode(hasText("合成考试"))
            ui.onNodeWithText("诊断码 E1",substring=true).assertDoesNotExist()
            org.junit.Assert.assertEquals(listOf("exams","exams","exams"),requests)
        } finally {
            CampusSession.resetSettings(ctx)
            Repository.user=""; Repository.pass=""; Repository.savedPass=false
        }
    }

    @Test fun partialExamIsReadableAndNextTermCanBeSelectedEvenAfterTableFailure() {
        val today = java.time.LocalDate.of(2026,12,23)
        val partial = AcademicReport(listOf(mapOf("课程名称" to "合成课程","考场" to "模拟考场","考试时间" to "上午")),
            today.toString(),null,null,"—","2026-2027-1",null,missingBatches=1)
        ui.setContent {
            var term by remember { mutableStateOf("") }
            var kind by remember { mutableStateOf("exams") }
            MaterialTheme {
                AcademicBody(appColors(false,0,210),kind,Modifier.size(320.dp,490.dp),
                    if(kind=="exams") partial else null, if(kind=="exams") "" else "S2",false,false,true,"",
                    { kind=it },{},{},{},{},term,academicTerms(today),{ term=it })
            }
        }
        val list=ui.onNodeWithTag("academic-list")
        list.performScrollToNode(hasText("另有 1 个批次",substring=true))
        list.performScrollToNode(hasText("考场  模拟考场"))
        ui.onNodeWithText("考试时间  上午").assertIsDisplayed()
        list.performScrollToIndex(0)
        ui.onNodeWithText("选课结果").performClick()
        ui.onNodeWithText("切换学期 · 教务默认").performClick()
        ui.onNodeWithText("2026-2027-2").performClick()
        ui.onNodeWithText("切换学期 · 2026-2027-2").assertExists()
    }

    @Test fun narrowScreenSelectionAndExamsReachTheirOwnOfficialEntries() {
        val opened=mutableListOf<String>()
        ui.setContent {
            var kind by remember { mutableStateOf("grades") }
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f,1.25f)) {
                    AcademicBody(appColors(false,0,210),kind,Modifier.size(266.dp,350.dp),null,"",
                        false,false,true,"",{kind=it},{},{},{},{opened.add(kind)})
                }
            }
        }
        for((id,title) in listOf("selection" to "选课结果","exams" to "考试安排")) {
            ui.onNodeWithText(title).assertIsDisplayed().performClick()
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("到官方教务核对"+title))
            ui.onNodeWithText("到官方教务核对"+title).performClick()
            ui.runOnIdle { org.junit.Assert.assertEquals(id,opened.last()) }
            ui.onNodeWithTag("academic-list").performScrollToIndex(0)
        }
    }

    @Test fun staleNoticeSearchAndLastRowCanBeReachedInShortViewport() {
        val data = AcademicReport((1..20).map { mapOf("课程名" to "示例课程" + it, "总评" to "88") },
            "2026-12-22", "3.4", null, null, null, null)
        ui.setContent {
            var filter by remember { mutableStateOf("") }
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale=1.55f)) {
                MaterialTheme {
                    AcademicBody(appColors(false,0,210), "grades", Modifier.size(300.dp,190.dp), data,
                        "本次查询未完成，请稍后重试。", false, false, true, filter, {}, {}, {}, {filter=it}, {})
                }
            }
        }
        val list = ui.onNodeWithTag("academic-list")
        list.performScrollToNode(hasText("显示上次成功查询的记录，并非本次结果。"))
        ui.onNodeWithText("显示上次成功查询的记录，并非本次结果。").assertIsDisplayed()
        list.performScrollToNode(hasText("示例课程20"))
        ui.onNodeWithText("示例课程20").assertIsDisplayed()
        list.performScrollToIndex(0)
        list.performScrollToNode(hasSetTextAction())
        ui.onNode(hasSetTextAction()).performTextInput("19")
        list.performScrollToNode(hasText("示例课程19"))
        ui.onNodeWithText("示例课程19").assertIsDisplayed()
        ui.onNodeWithText("示例课程20").assertDoesNotExist()
    }
}
