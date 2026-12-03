package com.njfu.schedule

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * 情侣课表：把一份课表编码成可复制的「情侣码」。
 *
 * 只在本机生成/解析，不经过任何服务器：
 *   NJFUCP1: + Base64URL(Deflate(JSON))
 *
 * JSON 用短字段名减小体积；解码端对长度、课程数、星期/节次/周次逐项校验，
 * 畸形文本（压缩炸弹、超长行、越界数据）一律返回 null，不让脏数据进界面。
 * 情侣码只含课表本身（课程名/老师/教室/节次/周次），不含账号密码和备忘录。
 */
object CoupleCode {

    const val PREFIX = "NJFUCP1:"

    /** 输入文本上限：正常情侣码不到 2KB，给足余量后再大都视为异常 */
    const val MAX_TEXT_LENGTH = 100_000
    /** 解压后的 JSON 上限（防压缩炸弹） */
    const val MAX_JSON_BYTES = 512 * 1024
    /** 一份课表的课程数上限（正常一学期 10~40 门） */
    const val MAX_COURSES = 200

    private val TOKEN_RE = Regex("NJFUCP1:([A-Za-z0-9_-]+)")

    /**
     * 生成情侣码。name 是展示给对方看的昵称；schedule 为当前课表。
     * 没有课程时也可以生成（对方导入会得到"空课表"提示，因此解码端要求至少一门课）。
     */
    fun encode(name: String, schedule: Schedule): String {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", name.trim().take(20))
        root.addProperty("t", schedule.term.trim().take(40))
        root.addProperty("s", schedule.termStartMonday.trim())
        root.addProperty("c", schedule.campus.take(4))
        val arr = JsonArray()
        // 与解码端的 MAX_COURSES 保持一致：自己生成的码一定能被对方导入
        for (c in schedule.courses.take(MAX_COURSES)) {
            val o = JsonObject()
            o.addProperty("n", c.name.trim().take(60))
            if (c.teacher.isNotBlank()) o.addProperty("t", c.teacher.trim().take(40))
            if (c.location.isNotBlank()) o.addProperty("l", c.location.trim().take(40))
            o.addProperty("d", c.day.coerceIn(0, 7))
            o.addProperty("a", c.startPeriod.coerceIn(1, 11))
            o.addProperty("b", c.endPeriod.coerceIn(1, 11))
            if (c.weeks.isNotEmpty()) o.addProperty("w", formatWeeks(c.weeks))
            if (c.kind.isNotEmpty()) o.addProperty("k", c.kind.take(6))
            if (c.startTime.isNotBlank()) o.addProperty("x", c.startTime.take(5))
            if (c.endTime.isNotBlank()) o.addProperty("y", c.endTime.take(5))
            arr.add(o)
        }
        root.add("k", arr)
        val packed = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(deflate(root.toString()))
        return PREFIX + packed
    }

    /** 解析情侣码；允许前后带聊天文字/换行（从微信、QQ 里整段复制也能识别） */
    fun decode(raw: String): PartnerSchedule? {
        if (raw.length > MAX_TEXT_LENGTH) return null
        val token = TOKEN_RE.find(raw)?.groupValues?.get(1) ?: return null
        if (token.length < 8 || token.length > MAX_TEXT_LENGTH) return null
        return try {
            val compressed = Base64.getUrlDecoder().decode(token)
            if (compressed.size > MAX_JSON_BYTES) return null
            val json = inflate(compressed)
            if (json.length > MAX_JSON_BYTES) return null
            parsePayload(json)
        } catch (_: Exception) {
            null
        }
    }

    /** 从一段文字里提取规范的情侣码（去掉聊天前后缀）；无法识别返回 null */
    fun normalize(raw: String): String? {
        if (raw.length > MAX_TEXT_LENGTH) return null
        val token = TOKEN_RE.find(raw)?.groupValues?.get(1) ?: return null
        return if (decode(raw) != null) PREFIX + token else null
    }

    /** 分享给对方的完整文案 */
    fun shareText(code: String): String =
        "【南林课程表 · 情侣码】\n" +
            "打开「南林课程表」→ 设置 → 情侣课表 → 粘贴导入 TA 的情侣码：\n" +
            code

    private fun deflate(text: String): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION, true)
        val out = ByteArrayOutputStream()
        try {
            d.setInput(text.toByteArray(Charsets.UTF_8))
            d.finish()
            val buf = ByteArray(2048)
            while (!d.finished()) {
                val n = d.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        } finally {
            d.end()
        }
        return out.toByteArray()
    }

    /** 解压并限制输出大小（Deflater 压缩比极高时可防内存被撑爆） */
    private fun inflate(bytes: ByteArray): String {
        val inf = Inflater(true)
        val out = ByteArrayOutputStream()
        var total = 0
        try {
            inf.setInput(bytes)
            val buf = ByteArray(2048)
            while (!inf.finished()) {
                val n = try {
                    inf.inflate(buf)
                } catch (_: java.util.zip.DataFormatException) {
                    return ""
                }
                if (n <= 0) break
                total += n
                if (total > MAX_JSON_BYTES) return ""
                out.write(buf, 0, n)
            }
        } finally {
            inf.end()
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun jStr(o: JsonObject, key: String): String {
        val e = o.get(key) ?: return ""
        if (e.isJsonNull || !e.isJsonPrimitive) return ""
        return runCatching { e.asString }.getOrDefault("")
    }

    private fun jInt(o: JsonObject, key: String, def: Int): Int {
        val e = o.get(key) ?: return def
        if (e.isJsonNull || !e.isJsonPrimitive) return def
        return runCatching { e.asInt }.getOrDefault(def)
    }

    private fun parsePayload(text: String): PartnerSchedule? {
        val root = try {
            JsonParser.parseString(text)
        } catch (_: Exception) {
            return null
        }
        if (!root.isJsonObject) return null
        val o = root.asJsonObject
        if (jInt(o, "v", 0) != 1) return null
        val name = jStr(o, "n").trim().take(20).ifBlank { "TA" }
        val term = jStr(o, "t").trim().take(40)
        val startRaw = jStr(o, "s").trim().take(10)
        val start = if (runCatching { LocalDate.parse(startRaw, DATE_FMT) }.isSuccess) startRaw else ""
        val campus = jStr(o, "c").takeIf { it in CampusTimes.labels } ?: "xz"
        val arrEl = o.get("k") ?: return null
        if (!arrEl.isJsonArray) return null
        val arr = arrEl.asJsonArray
        if (arr.size() > MAX_COURSES) return null
        val courses = ArrayList<Course>(arr.size())
        for (el in arr) {
            if (!el.isJsonObject) continue
            val r = el.asJsonObject
            val n = jStr(r, "n").trim().take(60)
            if (n.isEmpty()) continue
            val day = jInt(r, "d", -1)
            if (day !in 0..7) continue
            val p1 = jInt(r, "a", 0)
            val p2 = jInt(r, "b", 0)
            if (p1 !in 1..11 || p2 !in 1..11) continue
            val kind = jStr(r, "k").takeIf { it == "lab" || it == "intern" } ?: ""
            courses.add(
                Course(
                    id = "p${courses.size}",
                    name = n,
                    teacher = jStr(r, "t").trim().take(40),
                    location = jStr(r, "l").trim().take(40),
                    day = day,
                    startPeriod = minOf(p1, p2),
                    endPeriod = maxOf(p1, p2),
                    weeks = parseWeekNumbers(jStr(r, "w")),
                    startTime = jStr(r, "x").take(5),
                    endTime = jStr(r, "y").take(5),
                    kind = kind
                )
            )
        }
        if (courses.isEmpty()) return null
        return PartnerSchedule(name = name, term = term, termStartMonday = start, campus = campus, courses = courses)
    }

    /**
     * 把「我的第 N 周」换算成 TA 的第几周：按双方第一周周一对应的日历日期对齐。
     * 双方学期起始日不同（例如一个早开学一周）时，仍能看到对方真实那一周的课。
     * 返回 null = 这一周不在 TA 的学期范围内（不显示 TA 的课）；
     * TA 的起始日缺失/损坏时退化为按同样的周次显示。
     */
    fun partnerWeek(myTermStart: String, partnerTermStart: String, myWeek: Int): Int? {
        if (partnerTermStart.isBlank() || myTermStart.isBlank()) return myWeek.coerceIn(1, 53)
        return try {
            val myStart = LocalDate.parse(myTermStart, DATE_FMT)
            val pStart = LocalDate.parse(partnerTermStart, DATE_FMT)
            val monday = myStart.plusWeeks((myWeek - 1).toLong())
            val w = (ChronoUnit.DAYS.between(pStart, monday) / 7 + 1).toInt()
            if (w in 1..53) w else null
        } catch (_: Exception) {
            myWeek.coerceIn(1, 53)
        }
    }

    /** TA 在「我的第 myWeek 周」实际要上的课（周次按 TA 自己的学期换算） */
    fun coursesForWeek(partner: PartnerSchedule, myTermStart: String, myWeek: Int): List<Course> {
        val w = partnerWeek(myTermStart, partner.termStartMonday, myWeek) ?: return emptyList()
        return partner.courses.filter { it.weeks.isEmpty() || w in it.weeks }
    }
}
