package com.njfu.schedule

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.HttpURLConnection
import org.junit.*
import org.junit.Assert.*

class ModelGatewayTest {
    @Test fun checkResultsApplyOnlyToTheSameSavedProviderKeyAndRevision() {
        val a = Planner(DEEPSEEK_BASE + "/chat/completions","one","fixture-A")
        val first = PlannerState().replace(a)
        assertEquals(PlannerHealth.Configured, first.health)
        assertTrue(first.matchesListEndpoint(DEEPSEEK_BASE + "/models","fixture-A"))
        assertFalse(first.matchesListEndpoint("https://other.example","fixture-A"))
        assertFalse(first.matchesListEndpoint(DEEPSEEK_BASE,"fixture-B"))
        val replaced = first.replace(a, listed=true)
        assertEquals(PlannerHealth.Listed,replaced.health)
        assertFalse(replaced.accepts(first))
        assertFalse(first.replace(null).accepts(first))
        assertTrue(first.copy(health=PlannerHealth.Recheck).accepts(first))
    }
    private lateinit var server: MockWebServer
    private lateinit var gateway: ModelGateway
    private val fake = "fixture-only-not-a-real-key"
    @Before fun setup() {
        server = MockWebServer()
        server.start()
        gateway = ModelGateway { uri -> server.url(uri.rawPath).toUrl().openConnection() as HttpURLConnection }
    }
    @After fun teardown() = server.shutdown()
    private fun completion(message: JsonObject): String = JsonObject().apply {
        add("choices",JsonArray().apply { add(JsonObject().apply { add("message",message) }) })
    }.toString()
    private fun function(name: String="route_campus_query", args: String="""{"action":"rooms","keyword":"教学楼"}""") =
        JsonObject().apply { add("tool_calls",JsonArray().apply { add(JsonObject().apply {
            addProperty("type","function");add("function",JsonObject().apply {addProperty("name",name);addProperty("arguments",args)})
        }) }) }
    private fun notice(block: () -> Unit): String {
        try { block() } catch (e: ModelIssue) { return e.hint }
        error("expected ModelIssue")
    }

    @Test fun rootVersionedFullAndModelsUrlsPreserveOriginAndExcludeSecretCarriers() {
        assertEquals(DEEPSEEK_BASE + "/chat/completions", ModelUrls.from(DEEPSEEK_BASE).chat.toString())
        assertEquals("https://other.example/proxy/v1/models", ModelUrls.from("https://other.example/proxy/v1/chat/completions/").models.toString())
        assertEquals("https://other.example/v1/chat/completions", ModelUrls.from("https://other.example/v1/models").chat.toString())
        listOf("http://other.example","https://user@other.example","https://other.example/v1?k=secret",
            "https://chat.deepseek.com", "https://other.example/v1#page").forEach { assertTrue(notice { ModelUrls.from(it) }.isNotEmpty()) }
    }

    @Test fun discoveryUsesOnlyBearerGetFiltersMalformedAndDeduplicates() {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"deepseek-flash"},{"id":"future-model"},{"id":"future-model"},{"id":null},{"other":2}]}"""))
        assertEquals(listOf("deepseek-flash","future-model"), gateway.models(DEEPSEEK_BASE,fake))
        val req=server.takeRequest()
        assertEquals("GET",req.method); assertEquals("/models",req.path);assertEquals("Bearer "+fake,req.getHeader("Authorization"))
        assertEquals(0L,req.bodySize);assertEquals(1,server.requestCount)
    }

    @Test fun modelTextAndExplicitChatNeverTriggerToolsOrPassAlongCredentials() {
        val config = Planner("https://api.openai.com", "fixture", " Bearer $fake ")
        server.enqueue(MockResponse().setBody(completion(JsonObject().apply {
            addProperty("content","示例文字 {\"action\":\"balance\"}")
        })))
        assertEquals("reply",gateway.plan(config,"你好","rules")["action"].asString)
        val first = server.takeRequest()
        assertEquals("/v1/chat/completions",first.path)
        assertEquals("Bearer $fake", first.getHeader("Authorization"))
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":[{"type":"text","text":"OK"}]}}]}"""))
        assertEquals("OK",gateway.chat(Planner(DEEPSEEK_BASE,"demo",fake),"fixture"))
        val body=JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertFalse(body.has("tools"))
        assertFalse(body.toString().contains(fake))
        assertEquals(2,server.requestCount)
    }

    @Test fun officialPlanningConsumesOneAllowlistedToolCallAndNoPrivateRowsOrSecondTurn() {
        server.enqueue(MockResponse().setBody(completion(function())))
        val plan=gateway.plan(Planner(DEEPSEEK_BASE, "deepseek-flash",fake),"示例：教学楼","公开示例规则")
        assertEquals("rooms",plan["action"].asString)
        val req=server.takeRequest()
        assertEquals("/chat/completions",req.path); assertEquals("POST",req.method)
        val body=JsonParser.parseString(req.body.readUtf8()).asJsonObject
        assertTrue(body.has("tools"));assertEquals("disabled",body["thinking"].asJsonObject["type"].asString)
        assertEquals(2,body["messages"].asJsonArray.size());assertFalse(body.toString().contains(fake))
        assertEquals("deepseek-flash",body["model"].asString);assertEquals(1,server.requestCount)
    }

    @Test fun compatibleProviderKeepsItsModelAndSupportsFencedJson() {
        server.enqueue(MockResponse().setBody(completion(JsonObject().apply { addProperty("content","```json\n{\"action\":\"bus\"}\n```") })))
        val plan=gateway.plan(Planner("https://proxy.example/v1","my-custom-model",fake),"校车","rules")
        assertEquals("bus",plan["action"].asString)
        val req=server.takeRequest()
        assertEquals("/v1/chat/completions",req.path)
        val body=JsonParser.parseString(req.body.readUtf8()).asJsonObject
        assertFalse(body.has("thinking"));assertFalse(body.has("tools"));assertEquals("my-custom-model",body["model"].asString)
    }

    @Test fun providerErrorsDoNotLeakKeyOrServerTextAndNeverRedirect() {
        listOf(401 to "认证",402 to "余额",403 to "权限",404 to "接口",422 to "格式",429 to "频率",503 to "服务").forEach { (code,word) ->
            server.enqueue(MockResponse().setResponseCode(code).setBody("do-not-echo "+fake))
            val note=notice { gateway.models(DEEPSEEK_BASE,fake) }
            assertTrue(note.contains(code.toString()) && note.contains(word));assertFalse(note.contains(fake));assertFalse(note.contains("do-not-echo"))
        }
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"model_not_found"}}"""))
        assertTrue(notice { gateway.models(DEEPSEEK_BASE,fake) }.contains("模型不存在"))
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location",server.url("/other")))
        assertTrue(notice { gateway.models(DEEPSEEK_BASE,fake) }.contains("重定向"))
        assertEquals(9,server.requestCount)
    }

    @Test fun rejectUnapprovedToolOrActionAndIgnoreReasoningOnlyResponses() {
        listOf(function("unknown_tool"),function(args="""{"action":"unknown_action"}"""),
            JsonObject().apply { addProperty("reasoning_content","only");addProperty("content","") }).forEach { msg ->
            server.enqueue(MockResponse().setBody(completion(msg)))
            assertTrue(notice { gateway.plan(Planner(DEEPSEEK_BASE,"fixture",fake),"fixture","public") }.isNotEmpty())
        }
        assertEquals(3,server.requestCount)
    }
}
