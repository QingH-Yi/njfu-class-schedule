package com.njfu.schedule

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.HttpURLConnection
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlannerStaleReplyTest {
    @get:Rule val ui = createComposeRule()

    @Test fun switchingToLocalInAnotherSettingsWindowDiscardsLateRemoteToolPlan() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    entered.countDown()
                    if (!release.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody("""{"choices":[{"message":{"content":"{\"action\":\"write\"}"}}]}""")
                }
            }
            server.start()
            val gateway = ModelGateway { uri -> server.url(uri.rawPath).toUrl().openConnection() as HttpURLConnection }
            CampusSession.saveModel(ctx,Planner(DEEPSEEK_BASE,"test-model","test-key-not-real"))
            try {
                ui.setContent {
                    val power = rememberDormPower(ctx,"synthetic-guest")
                    CompositionLocalProvider(LocalPower provides power) {
                        MaterialTheme { CampusScreen(appColors(false,0,210),Schedule(),LocalDate.of(2026,12,23),1,modelGateway=gateway) {} }
                    }
                }
                ui.onNodeWithText("模型已配置").assertExists()
                ui.onNodeWithTag("campusQuestion").performTextInput("协助处理这件事项")
                ui.onNodeWithContentDescription("发送").performClick()
                ui.waitUntil(10000) { entered.count == 0L }
                ui.runOnUiThread { CampusSession.saveModel(ctx,null) }
                release.countDown()
                ui.waitUntil(15000) { ui.onAllNodes(hasText("本地模式") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("助手不会根据模型回复提交申请",substring=true).assertDoesNotExist()
                assertEquals(1,server.requestCount)
            } finally { release.countDown(); CampusSession.saveModel(ctx,null) }
        }
    }
}
