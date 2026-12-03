package com.njfu.schedule

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * 课程点评的网络层。这是全 App 唯一会把用户生成内容发到服务器的功能，
 * 其它一切（课表/账号/设置/情侣码）都只在本机。
 *
 * 匿名设计：首次使用生成一个随机 UUID 作为设备标识，服务端只存它的 SHA-256，
 * 不存学号、不存原始 id。用它实现「只能删自己的」和「每人只能点一次赞」。
 */
object ReviewApi {

    /** 服务端地址（部署后填）。留空 = 点评功能整体不显示。 */
    const val BASE_URL = ""

    /** 服务端可用性：为空时 UI 隐藏所有点评入口 */
    val enabled: Boolean get() = BASE_URL.isNotBlank()

    private const val TIMEOUT_MS = 8000
    private const val MAX_CONTENT = 500

    /** 点评列表 */
    data class Review(
        val id: Long,
        val recommend: Boolean,   // true=推荐 false=不推荐
        val content: String,
        val likes: Int,
        val createdAt: Long,   // epoch seconds
        val mine: Boolean,
        val liked: Boolean
    )

    data class ListResult(
        val reviews: List<Review>,
        val total: Int,
        val recommended: Int,
        val recommendRate: Double?   // 0..1，没有点评时 null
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

    fun list(course: String, teacher: String): Result<ListResult> {
        if (!enabled) return Result.Fail("点评服务未配置")
        val q = buildString {
            append("course=").append(enc(course))
            append("&teacher=").append(enc(teacher))
            append("&device=").append(enc(deviceId()))
        }
        return request("GET", "/api/reviews?$q", null) { code, obj ->
            if (code != 200) return@request fail(obj, code)
            Result.Ok(parseList(obj))
        }
    }

    /** 列表响应 → ListResult。抽出来方便单测（不走网络）。 */
    internal fun parseList(obj: JSONObject): ListResult {
        val arr = obj.optJSONArray("reviews") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            val r = arr.optJSONObject(i) ?: return@mapNotNull null
            Review(
                id = r.optLong("id"),
                recommend = r.optInt("rating", 1) == 2,
                content = r.optString("content"),
                likes = r.optInt("likes", 0),
                createdAt = r.optLong("createdAt", 0),
                mine = r.optBoolean("mine", false),
                liked = r.optBoolean("liked", false)
            )
        }
        val rate = obj.optDouble("recommendRate", Double.NaN).takeIf { !it.isNaN() }
        return ListResult(list, obj.optInt("total", list.size), obj.optInt("recommended", 0), rate)
    }

    /** 发布点评。recommend=true 推荐 / false 不推荐 */
    fun post(course: String, teacher: String, recommend: Boolean, content: String): Result<Long> {
        if (!enabled) return Result.Fail("点评服务未配置")
        val c = content.trim()
        if (c.isEmpty()) return Result.Fail("写点内容再发吧")
        if (c.length > MAX_CONTENT) return Result.Fail("内容太长了（最多 $MAX_CONTENT 字）")
        val body = JSONObject().apply {
            put("device", deviceId())
            put("course", course.trim().take(60))
            put("teacher", teacher.trim().take(40))
            put("rating", if (recommend) 2 else 1)
            put("content", c)
        }
        return request("POST", "/api/reviews", body) { code, obj ->
            if (code != 201) return@request fail(obj, code)
            Result.Ok(obj.optLong("id"))
        }
    }

    /** 点赞/取消赞，返回 (是否已赞, 最新赞数) */
    fun like(id: Long): Result<Pair<Boolean, Int>> {
        if (!enabled) return Result.Fail("点评服务未配置")
        val body = JSONObject().apply { put("device", deviceId()) }
        return request("POST", "/api/reviews/$id/like", body) { code, obj ->
            if (code != 200) return@request fail(obj, code)
            Result.Ok(obj.optBoolean("liked") to obj.optInt("likes", 0))
        }
    }

    fun delete(id: Long): Result<Unit> {
        if (!enabled) return Result.Fail("点评服务未配置")
        val body = JSONObject().apply { put("device", deviceId()) }
        return request("DELETE", "/api/reviews/$id", body) { code, obj ->
            if (code != 200) return@request fail(obj, code)
            Result.Ok(Unit)
        }
    }

    // ---- 内部 ----

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun fail(obj: JSONObject, code: Int): Result<Nothing> =
        Result.Fail(obj.optString("error").ifBlank { "请求失败（$code）" }, code)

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
            Result.Fail(if (e is java.net.SocketTimeoutException) "连接超时" else "网络异常，稍后再试")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 展示用："3 分钟前" / "2 小时前" / "3 天前" / "M月d日" */
    fun timeLabel(epochSeconds: Long, nowSeconds: Long = System.currentTimeMillis() / 1000): String {
        if (epochSeconds <= 0) return ""
        val diff = nowSeconds - epochSeconds
        return when {
            // 时钟偏差导致"未来"的时间，统一显示刚刚，不显示负数
            diff < 60 -> "刚刚"
            diff < 3600 -> "${diff / 60} 分钟前"
            diff < 86400 -> "${diff / 3600} 小时前"
            diff < 86400 * 30 -> "${diff / 86400} 天前"
            else -> {
                val d = java.time.Instant.ofEpochMilli(epochSeconds * 1000)
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                "${d.monthValue}月${d.dayOfMonth}日"
            }
        }
    }
}
