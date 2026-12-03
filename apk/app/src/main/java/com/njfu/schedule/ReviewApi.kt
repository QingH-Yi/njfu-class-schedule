package com.njfu.schedule

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * 课程推荐投票的网络层。这是全 App 唯一会把用户生成内容发到服务器的功能，
 * 其它一切（课表/账号/设置/情侣码）都只在本机。
 *
 * 模型：按 (课名, 老师) 维度，每人一票，推荐 / 不推荐，可改票。没有文字。
 * 匿名：首次使用生成一个随机 UUID 作为设备标识，服务端只存它的 SHA-256，
 * 不存学号、不存原始 id。用它实现「一人一票」。
 */
object ReviewApi {

    /** 服务端地址。留空 = 投票功能整体不显示。
     *  部署在阿里云 ECS（systemd 单元 njfu-review），HTTP 直连——投票是公开的汇总数字，
     *  不含任何敏感信息；上 HTTPS 需要域名和证书，当前没有。
     *  明文 HTTP 的放行在 network_security_config.xml 里只针对这个 IP。 */
    const val BASE_URL = "http://121.196.246.16:8787"

    /** 测试钩子：Robolectric 跑界面时关掉投票入口，别让 LaunchedEffect 真发 HTTP。
     *  生产代码不动它，默认 null = 跟随 BASE_URL 是否配置。 */
    @Volatile
    var enabledOverride: Boolean? = null

    /** 服务端可用性：为空时 UI 隐藏所有投票入口 */
    val enabled: Boolean get() = enabledOverride ?: BASE_URL.isNotBlank()

    private const val TIMEOUT_MS = 8000

    /** 某门课的投票结果。mine=null 表示还没投；rate=null 表示还没人投 */
    data class Tally(
        val recommend: Int,
        val notRecommend: Int,
        val total: Int,
        val rate: Double?,
        val mine: Boolean?
    )

    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        data class Fail(val error: String, val code: Int = 0) : Result<Nothing>()
    }

    /** 设备标识：首次生成后存本机。清空 App 数据 = 换一个身份（和"换台手机"一样）。 */
    fun deviceId(): String {
        val existing = Repository.reviewDeviceId
        if (existing.isNotBlank()) return existing
        val fresh = UUID.randomUUID().toString()
        Repository.reviewDeviceId = fresh
        return fresh
    }

    // ---- 对外接口（同步阻塞，调用方放 IO 线程）----

    /** 查某门课的投票结果，以及自己投了什么 */
    fun tally(course: String, teacher: String): Result<Tally> {
        if (!enabled) return Result.Fail("投票服务未配置")
        val q = buildString {
            append("course=").append(enc(course))
            append("&teacher=").append(enc(teacher))
            append("&device=").append(enc(deviceId()))
        }
        return request("GET", "/api/vote?$q", null) { code, obj ->
            if (code != 200) return@request fail(obj, code)
            Result.Ok(parseTally(obj))
        }
    }

    /** 投票（或改票）。返回最新的汇总 */
    fun vote(course: String, teacher: String, recommend: Boolean): Result<Tally> {
        if (!enabled) return Result.Fail("投票服务未配置")
        val body = JSONObject().apply {
            put("device", deviceId())
            put("course", course.trim().take(60))
            put("teacher", teacher.trim().take(40))
            put("recommend", recommend)
        }
        return request("POST", "/api/vote", body) { code, obj ->
            if (code != 200) return@request fail(obj, code)
            Result.Ok(parseTally(obj))
        }
    }

    // ---- 内部 ----

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun fail(obj: JSONObject, code: Int): Result<Nothing> =
        Result.Fail(obj.optString("error").ifBlank { "请求失败（$code）" }, code)

    /** 响应 → Tally。抽出来方便单测（不走网络）。 */
    internal fun parseTally(obj: JSONObject): Tally {
        val rec = obj.optInt("recommend", 0)
        val not = obj.optInt("notRecommend", 0)
        val rate = obj.optDouble("rate", Double.NaN).takeIf { !it.isNaN() }
        val mine = when {
            !obj.has("mine") || obj.isNull("mine") -> null
            else -> obj.optBoolean("mine", false)
        }
        return Tally(rec, not, obj.optInt("total", rec + not), rate, mine)
    }

    private inline fun <T> request(
        method: String,
        path: String,
        body: JSONObject?,
        parse: (Int, JSONObject) -> Result<T>
    ): Result<T> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(BASE_URL.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "njfu-class-schedule")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            val obj = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            parse(code, obj)
        } catch (e: Exception) {
            Result.Fail(
                when (e) {
                    is java.net.SocketTimeoutException -> "连接超时，服务器没响应"
                    is java.net.UnknownHostException -> "解析不了服务器地址"
                    is java.net.ConnectException -> "连不上服务器，请检查网络"
                    else -> "网络异常：${e.javaClass.simpleName}"
                }
            )
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 推荐率的展示文本："67% 推荐" / "还没人投"。
     *  用四舍五入而不是截断：0.667*100 浮点算出来是 66.69999，toInt 会显示 66% */
    fun rateLabel(t: Tally): String = when {
        t.total == 0 || t.rate == null -> "还没人投"
        else -> "${percent(t.rate)}% 推荐"
    }

    /** 0.667 → 67（四舍五入，夹到 0..100） */
    fun percent(rate: Double): Int = Math.round(rate * 100).toInt().coerceIn(0, 100)
}
