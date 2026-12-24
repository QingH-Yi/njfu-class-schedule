package com.njfu.schedule

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal const val DEEPSEEK_BASE = "https://api.deepseek.com"
internal const val DEEPSEEK_DEFAULT = "deepseek-flash"
private const val ROUTE_TOOL = "route_campus_query"
internal val plannerActions = linkedSetOf("balance","bills","grades","exams","selection","notices","loans","books",
    "bus","courts","leave","week","schedule","rooms","electricity","powerWeb","map","help","write")

internal fun cleanApiKey(raw: String) = raw.trim().replaceFirst(Regex("^Bearer[ \\t]+",RegexOption.IGNORE_CASE), "").trim()
// Deliberately not a data class: neither toString() nor diagnostics may print the API key.
internal class Planner(val endpoint: String, val model: String, key: String) {
    val key = cleanApiKey(key)
}
internal class ModelIssue(val hint: String, val httpStatus: Int? = null) : Exception(hint)

internal enum class PlannerHealth(val label: String) {
    Configured("模型已配置"), Listed("模型列表可读"), Working("模型可用"), Recheck("需检查密钥")
}

/** A saved model is not a verified chat credential. Request outcomes belong to one saved revision. */
internal data class PlannerState(val config: Planner? = null, val revision: Long = 0,
    val health: PlannerHealth = PlannerHealth.Configured) {
    fun replace(value: Planner?, listed: Boolean = false) =
        PlannerState(value, revision + 1, if (listed && value != null) PlannerHealth.Listed else PlannerHealth.Configured)
    fun accepts(request: PlannerState) = config != null && revision == request.revision && config === request.config
    fun matchesListEndpoint(endpoint: String, key: String): Boolean {
        val saved = config ?: return false
        return saved.key == key && runCatching {
            ModelUrls.from(endpoint).models == ModelUrls.from(saved.endpoint).models
        }.getOrDefault(false)
    }
}
internal data class ModelUrls(val chat: URI, val models: URI) {
    val officialDeepSeek get() = chat.host.equals("api.deepseek.com", true) && chat.port in listOf(-1,443)
    companion object {
        fun from(input: String): ModelUrls {
            val uri = runCatching { URI(input.trim().trimEnd('/')) }.getOrNull()
            if (uri == null || !uri.scheme.equals("https", true) || uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null)
                throw ModelIssue("API 地址必须为 HTTPS 接口，不能带用户名、查询参数或片段。")
            if (uri.host.lowercase() in setOf("deepseek.com","www.deepseek.com","chat.deepseek.com","platform.deepseek.com"))
                throw ModelIssue("这是 DeepSeek 网页地址。官方 API 地址为 https://api.deepseek.com。")
            val base = when {
                uri.rawPath.endsWith("/chat/completions") -> uri.rawPath.removeSuffix("/chat/completions")
                uri.rawPath.endsWith("/models") -> uri.rawPath.removeSuffix("/models")
                else -> uri.rawPath
            }
            val prefix = "https://" + uri.rawAuthority +
                if (base.isEmpty() && uri.host.equals("api.openai.com", true)) "/v1" else base
            return ModelUrls(URI(prefix + "/chat/completions"), URI(prefix + "/models"))
        }
    }
}

internal class ModelGateway(private val connect: (URI) -> HttpURLConnection = { it.toURL().openConnection() as HttpsURLConnection }) {
    private fun call(url: URI, key: String, body: JsonObject? = null): JsonObject {
        if (key.isBlank() || key.any { it !in '!'..'~' })
            throw ModelIssue("请核对 API Key，不能含空格、换行或不可见字符。")
        val conn = connect(url)
        try {
            conn.instanceFollowRedirects = false // never forward a credential to a redirect target
            conn.useCaches = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 55_000
            conn.requestMethod = if (body == null) "GET" else "POST"
            conn.setRequestProperty("Authorization","Bearer " + key)
            conn.setRequestProperty("Accept","application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type","application/json; charset=utf-8")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                val reader = conn.errorStream?.bufferedReader(Charsets.UTF_8)
                val diagnostic = reader?.use { r -> val chars = CharArray(3000); val n = r.read(chars); if (n > 0) String(chars,0,n) else "" }.orEmpty().lowercase()
                val reason = when {
                    status == 401 -> "API Key 未通过认证，请核对供应商与密钥。"
                    status == 402 -> "API 账户余额不足，请检查该密钥所属账户。"
                    status == 403 -> "供应商拒绝访问，请检查密钥权限和地区限制。"
                    status in listOf(400,404,422) && listOf("model_not_found","model not found","model does not exist","invalid model","unknown model","model_not_exist","model not exist").any { it in diagnostic } ->
                        "模型不存在或无访问权限，请读取可用模型后重新选择。"
                    status == 404 -> "接口或模型不存在，请核对 API 地址与模型 ID。"
                    status == 429 -> "供应商限制请求频率或配额，请稍后再试。"
                    status == 408 || status == 504 -> "供应商响应超时，请稍后再试。"
                    status in 500..599 -> "供应商服务暂时异常，请稍后再试。"
                    status in 300..399 -> "接口发生重定向；为保护密钥未继续，请填写最终 HTTPS 地址。"
                    status == 400 || status == 422 -> "供应商拒绝请求格式，请确认是对话模型和 OpenAI 兼容接口。"
                    else -> "供应商未接受请求，请检查配置。"
                }
                throw ModelIssue("HTTP " + status + "：" + reason, status)
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                try { JsonParser.parseReader(r).asJsonObject } catch (_: RuntimeException) { throw ModelIssue("接口没有返回有效 JSON，请检查 API 地址。") }
            }
        } catch (e: ModelIssue) { throw e }
        catch (_: SocketTimeoutException) { throw ModelIssue("连接或响应超时，请检查网络后重试。") }
        catch (_: UnknownHostException) { throw ModelIssue("无法解析 API 域名，请检查地址与网络。") }
        catch (_: SSLException) { throw ModelIssue("HTTPS 证书验证或安全连接失败。请核对地址与设备时间。") }
        catch (_: IOException) { throw ModelIssue("无法连接 API 服务，请检查网络或代理。") }
        finally { conn.disconnect() }
    }

    fun models(input: String, key: String): List<String> {
        val response = call(ModelUrls.from(input).models,cleanApiKey(key))
        val ids = response["data"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { row ->
            if (!row.isJsonObject) null else row.asJsonObject["id"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.takeIf { it.isNotBlank() && it.length <= 200 && it.none(Char::isISOControl) }
        }?.distinct().orEmpty()
        if (ids.isEmpty()) throw ModelIssue("接口未列出可用模型；可按供应商说明手动填写模型 ID。")
        return ids
    }

    private fun completion(config: Planner, question: String, prompt: String, route: Boolean): JsonObject {
        val urls = ModelUrls.from(config.endpoint)
        val body = JsonObject().apply {
            addProperty("model", config.model.trim())
            addProperty("stream", false)
            add("messages", JsonArray().apply {
                for ((role,content) in listOf("system" to prompt, "user" to question))
                    add(JsonObject().apply { addProperty("role",role); addProperty("content",content) })
            })
            if (urls.officialDeepSeek) {
                // A single routing decision: do not upload tool results or start a paid second turn.
                add("thinking", JsonObject().apply { addProperty("type","disabled") })
            }
            if (route && urls.officialDeepSeek) {
                add("tools", JsonArray().apply { add(JsonObject().apply {
                    addProperty("type","function")
                    add("function", JsonObject().apply {
                        addProperty("name", ROUTE_TOOL)
                        addProperty("description","选择一个受支持的本地校园查询，不执行任何写操作。")
                        add("parameters", JsonObject().apply {
                            addProperty("type","object")
                            add("properties", JsonObject().apply {
                                for (field in listOf("action","date","campus","slot","keyword"))
                                    add(field, JsonObject().apply {
                                        addProperty("type","string")
                                        if (field == "action") add("enum", JsonArray().apply { plannerActions.forEach { add(it) } })
                                    })
                            })
                            add("required", JsonArray().apply { add("action") })
                        })
                    })
                }) })
            }
        }
        val res = call(urls.chat,config.key,body)
        try {
            val choice = res["choices"].asJsonArray.first().asJsonObject
            if (choice["finish_reason"]?.takeIf { it.isJsonPrimitive }?.asString == "length")
                throw ModelIssue("模型回复被截断，请缩短问题后重试。")
            return choice["message"].asJsonObject
        } catch (_: RuntimeException) {
            throw ModelIssue("未收到对话消息，请确认地址支持 Chat Completions。")
        }
    }

    private fun content(msg: JsonObject): String {
        val value = msg["content"]
        val text = when {
            value == null -> ""
            value.isJsonPrimitive && value.asJsonPrimitive.isString -> value.asString
            value.isJsonArray -> value.asJsonArray.mapNotNull { part ->
                val chunk = part.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                if (chunk["type"]?.takeIf { it.isJsonPrimitive }?.asString != "text") return@mapNotNull null
                chunk["text"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            }.joinToString("")
            else -> ""
        }.trim()
        if (text.isBlank()) throw ModelIssue("模型未返回正文，请确认该模型支持对话。")
        return text
    }

    fun chat(config: Planner, question: String): String {
        val msg = completion(config,question,
            "你是南林助手的问答模块。请直接回答当前问题。手机端能独立查询校园数据，你看不到结果，不得编造结果或声称已执行操作。介绍功能时依据以下手机端说明：$campusHelp",false)
        return content(msg)
    }

    fun plan(config: Planner, question: String, prompt: String): JsonObject {
        val msg = completion(config,question,prompt,true)
        try {
            val calls = msg["tool_calls"]?.takeIf { it.isJsonArray }?.asJsonArray
            val args = if (calls != null && calls.size() > 0) {
                if (calls.size() != 1) throw ModelIssue("模型要求同时调用多个工具，本机未执行。")
                val fn = calls[0].asJsonObject["function"].asJsonObject
                if (fn["name"].asString != ROUTE_TOOL) throw ModelIssue("模型返回未授权的工具，本机未执行。")
                val args = fn["arguments"]
                if (args.isJsonObject) args.asJsonObject else JsonParser.parseString(args.asString).asJsonObject
            } else {
                val content = content(msg)
                if (!content.startsWith("{") && !content.startsWith("[") && !content.startsWith("```")) {
                    // Plain text is display-only. Never extract an action from prose.
                    return JsonObject().apply { addProperty("action","reply"); addProperty("text",content) }
                }
                JsonParser.parseString(content.replaceFirst(Regex("(?i)^```(?:json)?"),"").removeSuffix("```").trim()).asJsonObject
            }
            if (args["action"]?.takeIf { it.isJsonPrimitive }?.asString !in plannerActions)
                throw ModelIssue("模型返回了不支持的查询，本机未执行。")
            return args
        } catch (e: ModelIssue) { throw e }
        catch (_: RuntimeException) { throw ModelIssue("模型回复不是有效的校园查询。请确认使用对话模型，而非向量或图片模型。") }
    }
}
