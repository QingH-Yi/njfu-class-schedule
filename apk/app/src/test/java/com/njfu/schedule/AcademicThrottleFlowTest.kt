package com.njfu.schedule

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AcademicThrottleFlowTest {
    @get:Rule val ui=createComposeRule()
    @Test fun examPageAssistantAndOverviewReuseOneConfirmedExamResultThenRefreshWithoutErasingIt() {
        val ctx=ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx);CampusSession.resetSettings(ctx)
        Repository.user="fixture-pacing";Repository.pass="example";Repository.savedPass=true
        val schedule=Schedule(term="2026-2027-1")
        Repository.saveSchedule(schedule)
        var ms=0L
        val gate=AcademicReadGate(CoroutineScope(Dispatchers.Main.immediate)){ms}
        val today=LocalDate.of(2026,12,24)
        val calls=mutableListOf<String>()
        val fixture: CampusCall={_,_,req ->
            val kind=req["kind"].asString
            calls+=kind
            when {
                kind=="grades" -> """{"items":[],"date":"2026-12-24","gpa":"3.4","credits":"12"}"""
                calls.count { it=="exams" }==1 -> """{"items":[{"课程名称":"合成考试","考场":"模拟地点"}],"date":"2026-12-24","exams":"1"}"""
                else -> "教务服务未响应。"
            }
        }
        var page by mutableStateOf("exams")
        var summary=""
        try {
            ui.setContent {
                val power=rememberDormPower(ctx,"fixture-pacing")
                CompositionLocalProvider(LocalPower provides power) { MaterialTheme {
                    if(page=="exams") AcademicScreen(appColors(false,0,210),today,"exams",0,Modifier.size(360.dp,560.dp),{},{},{},fixture,gate)
                    else key(page) { CampusScreen(appColors(false,0,210),schedule,today,1,start=page,onOverview={_,v->summary=v},
                        campusCall=fixture,readGate=gate){} }
                } }
            }
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("合成考试"))
            ui.onNodeWithTag("academic-list").performScrollToIndex(0)
            repeat(3){ui.onNodeWithContentDescription("刷新考试安排").performClick()}
            assertEquals(listOf("exams"),calls)
            ui.runOnIdle { page="chat" }
            ui.onNodeWithTag("campusQuestion").performTextInput("考试安排")
            ui.onNodeWithContentDescription("发送").performClick()
            ui.onNodeWithText("未再次访问教务",substring=true).assertExists()
            assertEquals(listOf("exams"),calls)
            ui.runOnIdle { page="overview" }
            ui.waitUntil(5000){summary.contains("exams")}
            assertEquals(listOf("exams","grades"),calls)
            ui.runOnIdle { page="exams" }
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("合成考试"))
            ui.onNodeWithTag("academic-list").performScrollToIndex(0)
            ui.runOnIdle { ms+=60_000L }
            ui.onNodeWithContentDescription("刷新考试安排").performClick()
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("教务服务未响应。"))
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("合成考试"))
            ui.onNodeWithTag("academic-list").performScrollToIndex(0)
            ui.onNodeWithContentDescription("刷新考试安排").performClick()
            assertEquals(listOf("exams","grades","exams"),calls)
        } finally {
            gate.reset(); CampusSession.resetSettings(ctx);Repository.user="";Repository.pass="";Repository.savedPass=false
        }
    }

    @Test fun longRunningExamCanBeLeftAndRejoinedWithoutAnOldScreenPublishing() {
        val ctx=ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx);CampusSession.resetSettings(ctx)
        Repository.user="fixture-long-read";Repository.pass="test-only";Repository.savedPass=true
        val schedule=Schedule(term="2026-2027-1"); Repository.saveSchedule(schedule)
        var ms=0L
        val gate=AcademicReadGate(CoroutineScope(Dispatchers.Main.immediate)){ms}
        val today=LocalDate.of(2026,12,24)
        val finish=CompletableDeferred<Unit>()
        var page by mutableStateOf("exams")
        var calls=0; var published=0
        val fixture: CampusCall={_,_,req ->
            assertEquals("exams",req["kind"].asString)
            calls++;finish.await()
            """{"items":[{"课程名称":"模拟长查询"}],"date":"2026-12-24","exams":"1"}"""
        }
        try {
            ui.setContent {
                val power=rememberDormPower(ctx,"fixture-long-read")
                CompositionLocalProvider(LocalPower provides power) { MaterialTheme {
                    when(page) {
                        "exams" -> AcademicScreen(appColors(false,0,210),today,"exams",0,Modifier.size(360.dp,560.dp),
                            {},{},{published++},fixture,gate)
                        "chat" -> CampusScreen(appColors(false,0,210),schedule,today,1,start="chat",campusCall=fixture,readGate=gate){}
                        else -> Unit
                    }
                } }
            }
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("至少间隔 10 秒",substring=true))
            ui.runOnIdle { ms+=180_000L;page="chat" }
            ui.onNodeWithTag("campusQuestion").performTextInput("考试安排")
            ui.onNodeWithContentDescription("发送").performClick()
            ui.onNodeWithText("至少间隔 10 秒",substring=true).assertExists()
            assertEquals(1,calls)
            ui.runOnIdle { page="away" }
            ui.waitForIdle()
            ui.runOnIdle { finish.complete(Unit) }
            ui.waitForIdle()
            assertEquals(0,published)
            ui.runOnIdle { page="exams" }
            ui.onNodeWithTag("academic-list").performScrollToNode(hasText("模拟长查询"))
            assertEquals(1,calls); assertEquals(1,published)
        } finally {
            gate.reset(); CampusSession.resetSettings(ctx);Repository.user="";Repository.pass="";Repository.savedPass=false
        }
    }

}
