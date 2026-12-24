package com.njfu.schedule

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.JsonParser
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.HttpURLConnection
import java.time.LocalDate
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlannerAppFlowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun enabledChatStillDispatchesExamsAndGradesToCampusAndDoesNotLoopAfterLogin() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        CampusSession.resetSettings(ctx)
        Repository.user="sample-guest"
        Repository.pass="demo-pass"
        Repository.savedPass=true
        CampusSession.saveModel(ctx,Planner(DEEPSEEK_BASE,"demo","dummy-key"))
        val calls=mutableListOf<String>()
        val run: CampusCall = { _, _, request ->
            val action = if (request["action"].asString=="academic") request["kind"].asString else request["action"].asString
            calls += action
            when(action) {
                "exams" -> "REAUTH:登录已过期。诊断码 E1。"
                "login" -> "ok"
                "grades" -> """{"date":"2026-12-23","items":[{"课程名称":"合成课","成绩":"88"}]}"""
                "selection" -> """{"date":"2026-12-23","items":[{"选课状态":"模拟选课已确认"}]}"""
                else -> error("Unexpected action")
            }
        }
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401))
            val gateway=ModelGateway { uri -> server.url(uri.rawPath).toUrl().openConnection() as HttpURLConnection }
            ui.setContent {
                val power = rememberDormPower(ctx,"test-guest")
                CompositionLocalProvider(LocalPower provides power) {
                    MaterialTheme { CampusScreen(appColors(false,0,210), Schedule(), LocalDate.of(2026,12,23), 1,
                        modelGateway=gateway,campusCall=run) {} }
                }
            }
            fun submit(q: String) {
                ui.onNodeWithTag("campusQuestion").performTextInput(q)
                ui.onNodeWithContentDescription("发送").performClick()
            }
            try {
                ui.onNodeWithText("直接问模型").performClick()
                submit("考试安排")
                ui.onNodeWithText("用已保存的账号重新登录").performScrollTo().performClick()
                ui.onNodeWithText("南林统一身份认证").assertDoesNotExist()
                ui.onNodeWithText("当前服务仍未接受登录",substring=true).assertExists()
                submit("成绩")
                ui.onNodeWithText("njfu-mcp · 课程成绩\n课程名称：合成课  成绩：88").assertExists()
                submit("用njfu_jw_selection查一下")
                ui.onNodeWithText("模拟选课已确认",substring=true).assertExists()
                assertEquals(listOf("exams","login","exams","grades","selection"),calls)
                assertEquals(0,server.requestCount)
            } finally {
                CampusSession.saveModel(ctx,null)
                CampusSession.resetSettings(ctx)
                Repository.user=""; Repository.pass=""; Repository.savedPass=false
            }
        }
    }
    @Test fun testChatThenAskAboutACourseWithoutLocalKeywordInterception() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        CampusSession.saveModel(ctx,Planner(DEEPSEEK_BASE,"demo","dummy-key"))
        MockWebServer().use { server ->
            server.start()
            val gateway=ModelGateway { uri -> server.url(uri.rawPath).toUrl().openConnection() as HttpURLConnection }
            for (text in listOf("OK","模型测试回复","普通问答正文")) {
                server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"$text"}}]}"""))
            }
            ui.setContent {
                val power = rememberDormPower(ctx,"test-guest")
                CompositionLocalProvider(LocalPower provides power) {
                    MaterialTheme { CampusScreen(appColors(false,0,210), Schedule(), LocalDate.of(2026,12,23), 1, modelGateway=gateway) {} }
                }
            }
            try {
                ui.onNodeWithText("模型已配置").performClick()
                ui.onNodeWithText("测试对话（发送一次，可能计费）").performScrollTo().performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("对话测试成功",substring=true).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("同意并启用模型辅助").performScrollTo().performClick()
                ui.onNodeWithText("模型可用").assertExists()
                ui.onNodeWithText("直接问模型").performClick()
                ui.onNodeWithTag("campusQuestion").performTextInput("考试应该怎么复习")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("模型测试回复",substring=true).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("直接问模型").performClick()
                ui.onNodeWithTag("campusQuestion").performTextInput("你好")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("普通问答正文",substring=true).fetchSemanticsNodes().isNotEmpty() }
                assertEquals(3,server.requestCount)
                assertTrue(server.takeRequest().body.readUtf8().contains("只回复 OK"))
                assertFalse(server.takeRequest().body.readUtf8().contains("tools"))
                assertFalse(server.takeRequest().body.readUtf8().contains("模型测试回复"))
            } finally { CampusSession.saveModel(ctx,null) }
        }
    }
    @Test fun discoverSelectEnableSendThenShowAnActionableProviderError() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        CampusSession.saveModel(ctx,null)
        MockWebServer().use { server ->
            server.start()
            val gateway=ModelGateway { uri -> server.url(uri.rawPath).toUrl().openConnection() as HttpURLConnection }
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"deepseek-flash"},{"id":"fixture-picked"}]}"""))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":null,"tool_calls":[{"type":"function","function":{"name":"route_campus_query","arguments":"{\"action\":\"write\"}"}}]}}]}"""))
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"credential-error-fixture"}}"""))
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"fixture-picked"}]}"""))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{\"action\":\"help\"}"}}]}"""))
            ui.setContent {
                val power = rememberDormPower(ctx,"test-guest")
                CompositionLocalProvider(LocalPower provides power) {
                    MaterialTheme { CampusScreen(appColors(false,0,210), Schedule(), LocalDate.of(2026,12,23), 1, modelGateway=gateway) {} }
                }
            }
            try {
                ui.onNodeWithText("本地模式").performClick()
                ui.onNodeWithText("使用 DeepSeek 官方配置").performScrollTo().performClick()
                ui.onNodeWithTag("api-API Key").performScrollTo().performTextInput("fixture-only-no-real-key")
                ui.onNodeWithText("读取可用模型（检查连接）").performScrollTo().performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("fixture-picked").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("fixture-picked").performClick()
                ui.onNodeWithText("同意并启用模型辅助").performScrollTo().performClick()
                ui.onNodeWithText("模型列表可读").assertExists()
                ui.onNodeWithTag("campusQuestion").performTextInput("协助处理这件事项")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("助手不会根据模型回复提交申请",substring=true).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("模型可用").assertExists()
                ui.onNodeWithTag("campusQuestion").performTextInput("再处理另一件事项")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("HTTP 401",substring=true).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("需检查密钥").assertExists()
                ui.onNodeWithTag("campusQuestion").performTextInput("帮我想想办法")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.onNodeWithText("本次未发送给模型",substring=true).assertExists()
                assertEquals(3,server.requestCount)
                ui.onNodeWithText("需检查密钥").performClick()
                ui.onNodeWithText("读取可用模型（检查连接）").performScrollTo().performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithTag("model-choice-fixture-picked").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("model-choice-fixture-picked").performClick()
                ui.onNodeWithContentDescription("返回").performClick() // no save required with unchanged key/endpoint
                ui.onNodeWithText("模型列表可读").assertExists()
                ui.onNodeWithTag("campusQuestion").performTextInput("请给另一个建议")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("模型可用").fetchSemanticsNodes().isNotEmpty() }
                assertEquals("GET",server.takeRequest().method)
                val send=server.takeRequest()
                assertEquals("/chat/completions",send.path)
                assertEquals("fixture-picked",JsonParser.parseString(send.body.readUtf8()).asJsonObject["model"].asString)
                assertEquals(5,server.requestCount)
            } finally { CampusSession.saveModel(ctx,null) }
        }
    }
}
