package com.njfu.schedule

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater

/** 情侣码编解码 / 周次对齐的回归测试（纯 JVM，不依赖安卓） */
class CoupleCodeTest {

    private fun schedule(vararg courses: Course) = Schedule(
        term = "2026-2027-1",
        termStartMonday = "2026-08-31",
        campus = "xz",
        courses = courses.toList()
    )

    /** 与 CoupleCode 相同的压缩包装，用于构造各种畸形/超大输入 */
    private fun pack(json: String): String {
        val d = Deflater(Deflater.BEST_COMPRESSION, true)
        val out = ByteArrayOutputStream()
        try {
            d.setInput(json.toByteArray(Charsets.UTF_8))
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
        return "NJFUCP1:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(out.toByteArray())
    }

    private fun payload(arr: JsonArray): String {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        root.addProperty("t", "2026-2027-1")
        root.addProperty("s", "2026-08-31")
        root.addProperty("c", "xz")
        root.add("k", arr)
        return pack(root.toString())
    }

    private fun courseJson(n: String, d: Int, a: Int, b: Int, w: String? = null): JsonObject =
        JsonObject().apply {
            addProperty("n", n)
            addProperty("d", d)
            addProperty("a", a)
            addProperty("b", b)
            if (w != null) addProperty("w", w)
        }

    @Test
    fun roundTripPreservesFields() {
        val c1 = Course(
            id = "a", name = "高等数学", teacher = "张老师", location = "教五-101",
            day = 1, startPeriod = 1, endPeriod = 2, weeks = (1..16).toList()
        )
        val c2 = Course(
            id = "b", name = "金工实习", teacher = "李老师", location = "",
            day = 0, startPeriod = 1, endPeriod = 11, weeks = (3..5).toList(), kind = "intern"
        )
        val code = CoupleCode.encode("小美", schedule(c1, c2))
        assertTrue("应以 NJFUCP1: 开头", code.startsWith(CoupleCode.PREFIX))

        val p = CoupleCode.decode(code)!!
        assertEquals("小美", p.name)
        assertEquals("2026-2027-1", p.term)
        assertEquals("2026-08-31", p.termStartMonday)
        assertEquals("xz", p.campus)
        assertEquals(2, p.courses.size)

        val x = p.courses[0]
        assertEquals("高等数学", x.name)
        assertEquals("张老师", x.teacher)
        assertEquals("教五-101", x.location)
        assertEquals(1, x.day)
        assertEquals(1, x.startPeriod)
        assertEquals(2, x.endPeriod)
        assertEquals((1..16).toList(), x.weeks)

        val y = p.courses[1]
        assertEquals(0, y.day)
        assertEquals("intern", y.kind)
        assertTrue(y.isIntern)
        assertEquals((3..5).toList(), y.weeks)
    }

    @Test
    fun shareTextCanBeDecodedAsIs() {
        val c = Course(
            id = "a", name = "大学英语", teacher = "", location = "",
            day = 2, startPeriod = 3, endPeriod = 4,
            weeks = (1..8).toList()
        )
        val code = CoupleCode.encode("阿明", schedule(c))
        val share = CoupleCode.shareText(code)
        // 从微信/QQ 整段复制（前后带聊天文字、换行）也能识别
        val decoded = CoupleCode.decode("前面是聊天记录\n$share\n后面还有一句")
        assertEquals("阿明", decoded!!.name)
        assertEquals("大学英语", decoded.courses[0].name)
    }

    @Test
    fun normalizeStripsChatNoise() {
        val code = CoupleCode.encode("阿明", schedule(
            Course(
                id = "a", name = "线性代数", teacher = "", location = "",
                day = 3, startPeriod = 5, endPeriod = 6, weeks = listOf(2)
            )
        ))
        assertEquals(code, CoupleCode.normalize("xx ${CoupleCode.shareText(code)} yy"))
        assertNull(CoupleCode.normalize("没有情侣码的普通文字"))
    }

    @Test
    fun noteAndCreditAreNotIncluded() {
        val c = Course(
            id = "a", name = "高数", teacher = "", location = "",
            day = 1, startPeriod = 1, endPeriod = 2,
            weeks = listOf(1), note = "我的小秘密", credit = "4.0"
        )
        val p = CoupleCode.decode(CoupleCode.encode("我", schedule(c)))!!
        assertNull("备忘录属于隐私，不应写进情侣码", p.courses[0].note)
        assertNull("学分也不写进情侣码", p.courses[0].credit)
    }

    @Test
    fun malformedInputReturnsNull() {
        assertNull(CoupleCode.decode(""))
        assertNull(CoupleCode.decode("hello"))
        assertNull(CoupleCode.decode("NJFUCP1:"))
        assertNull(CoupleCode.decode("NJFUCP1:AAAA"))
        assertNull(CoupleCode.decode("NJFUCP1:" + "A".repeat(CoupleCode.MAX_TEXT_LENGTH)))
        // 截断的码
        val ok = CoupleCode.encode("小美", schedule(
            Course(
                id = "a", name = "体育", teacher = "", location = "",
                day = 5, startPeriod = 1, endPeriod = 2, weeks = listOf(1)
            )
        ))
        assertNull(CoupleCode.decode(ok.dropLast(6)))
    }

    @Test
    fun invalidCoursesAreDroppedAndNamesTruncated() {
        val arr = JsonArray()
        arr.add(courseJson("好课", 1, 2, 1, "1-4"))
        arr.add(courseJson("坏星期", 9, 1, 2))
        arr.add(courseJson("坏节次", 1, 0, 2))
        arr.add(courseJson("  ", 1, 1, 2))
        arr.add(courseJson("x".repeat(200), 1, 1, 2))
        val p = CoupleCode.decode(payload(arr))!!

        assertEquals(2, p.courses.size)
        assertEquals("好课", p.courses[0].name)
        // 区间反了就按小到大规范化
        assertEquals(1, p.courses[0].startPeriod)
        assertEquals(2, p.courses[0].endPeriod)
        // 超长课名截到 60 字
        assertEquals(60, p.courses[1].name.length)
    }

    @Test
    fun tooManyCoursesRejected() {
        val arr = JsonArray()
        repeat(CoupleCode.MAX_COURSES + 1) {
            arr.add(courseJson("课$it", 1, 1, 1))
        }
        assertNull(CoupleCode.decode(payload(arr)))
    }

    @Test
    fun emptyScheduleCodeCannotBeImported() {
        val code = CoupleCode.encode("小美", Schedule())
        assertNull("空课表没有可绑定的内容", CoupleCode.decode(code))
    }

    @Test
    fun oversizedPayloadRejected() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        root.add("k", JsonArray())
        root.addProperty("pad", "a".repeat(CoupleCode.MAX_JSON_BYTES + 1024))
        assertNull(CoupleCode.decode(pack(root.toString())))
    }

    @Test
    fun partnerWeekAlignsByCalendarDate() {
        // 我 8/31 开学，TA 早一周（8/24）：我的第 2 周 = TA 的第 3 周
        assertEquals(3, CoupleCode.partnerWeek("2026-08-31", "2026-08-24", 2))
        // TA 晚一周（9/7）：我的第 2 周 = TA 的第 1 周；我的第 1 周 TA 还没开学
        assertEquals(1, CoupleCode.partnerWeek("2026-08-31", "2026-09-07", 2))
        assertNull(CoupleCode.partnerWeek("2026-08-31", "2026-09-07", 1))
        // 起始日缺失时按同样周次显示
        assertEquals(5, CoupleCode.partnerWeek("2026-08-31", "", 5))
        // 超出 TA 的学期范围
        assertNull(CoupleCode.partnerWeek("2026-08-31", "2026-08-31", 60))
    }

    @Test
    fun coursesForWeekFiltersByPartnerWeeks() {
        val p = PartnerSchedule(
            name = "小美", termStartMonday = "2026-08-31", campus = "xz",
            courses = listOf(
                Course(
                    id = "p0", name = "只在第2周", teacher = "", location = "",
                    day = 1, startPeriod = 1, endPeriod = 2, weeks = listOf(2)
                ),
                Course(
                    id = "p1", name = "全学期", teacher = "", location = "",
                    day = 2, startPeriod = 3, endPeriod = 4, weeks = emptyList()
                )
            )
        )
        assertEquals(listOf("全学期"), CoupleCode.coursesForWeek(p, "2026-08-31", 1).map { it.name })
        assertEquals(
            listOf("只在第2周", "全学期"),
            CoupleCode.coursesForWeek(p, "2026-08-31", 2).map { it.name }
        )
        // TA 还没开学：一门都不显示
        assertTrue(
            CoupleCode.coursesForWeek(
                p.copy(termStartMonday = "2026-09-07"), "2026-08-31", 1
            ).isEmpty()
        )
    }

    @Test
    fun encodedCodeHasNoPlainCredentialsOrMemo() {
        val c = Course(
            id = "a", name = "高数", teacher = "张老师", location = "教五-101",
            day = 1, startPeriod = 1, endPeriod = 2, weeks = listOf(1),
            note = "secret-memo", credit = "4"
        )
        val code = CoupleCode.encode("小美", schedule(c))
        assertFalse("情侣码里不应出现明文备忘录", code.contains("secret-memo"))
        assertFalse("情侣码里不应出现账号", code.contains("student-id"))
    }

    // ---- 边界场景 ----

    @Test
    fun weeksOutsideRangeAreDropped() {
        val arr = JsonArray()
        arr.add(courseJson("越界周次", 1, 1, 2, "0,1-4,54,99"))
        val p = CoupleCode.decode(payload(arr))!!
        assertEquals("只保留 1..53 内的周次", listOf(1, 2, 3, 4), p.courses[0].weeks)
    }

    @Test
    fun emptyWeeksMeansWholeTerm() {
        val arr = JsonArray()
        arr.add(courseJson("全学期", 1, 1, 2))
        val p = CoupleCode.decode(payload(arr))!!
        assertTrue("没写周次 = 全学期", p.courses[0].weeks.isEmpty())
        assertTrue(
            "全学期课在任何周都显示",
            CoupleCode.coursesForWeek(p, "2026-08-31", 30).isNotEmpty()
        )
    }

    @Test
    fun missingStartDateFallsBackToSameWeekNumber() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        // 故意不带 "s"
        val arr = JsonArray()
        arr.add(courseJson("课", 1, 1, 2, "3"))
        root.add("k", arr)
        val p = CoupleCode.decode(pack(root.toString()))!!
        assertEquals("起始日缺失时留空", "", p.termStartMonday)
        // 退化：按同样周次显示，第 3 周有课、第 4 周没有
        assertTrue(CoupleCode.coursesForWeek(p, "2026-08-31", 3).isNotEmpty())
        assertTrue(CoupleCode.coursesForWeek(p, "2026-08-31", 4).isEmpty())
    }

    @Test
    fun badStartDateIsDiscardedNotThrown() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        root.addProperty("s", "not-a-date")
        val arr = JsonArray()
        arr.add(courseJson("课", 1, 1, 2))
        root.add("k", arr)
        val p = CoupleCode.decode(pack(root.toString()))!!
        assertEquals("非法日期丢弃", "", p.termStartMonday)
        assertTrue(CoupleCode.coursesForWeek(p, "2026-08-31", 1).isNotEmpty())
    }

    @Test
    fun unknownCampusFallsBackToDefault() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        root.addProperty("c", "zz")
        val arr = JsonArray()
        arr.add(courseJson("课", 1, 1, 2))
        root.add("k", arr)
        val p = CoupleCode.decode(pack(root.toString()))!!
        assertEquals("未知校区回退新庄", "xz", p.campus)
    }

    @Test
    fun blankNicknameFallsBackToTa() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "   ")
        val arr = JsonArray()
        arr.add(courseJson("课", 1, 1, 2))
        root.add("k", arr)
        val p = CoupleCode.decode(pack(root.toString()))!!
        assertEquals("空昵称显示 TA", "TA", p.name)
    }

    @Test
    fun longNicknameIsTruncated() {
        val code = CoupleCode.encode("名".repeat(50), schedule(
            Course(
                id = "a", name = "课", teacher = "", location = "",
                day = 1, startPeriod = 1, endPeriod = 2, weeks = listOf(1)
            )
        ))
        val p = CoupleCode.decode(code)!!
        assertEquals(20, p.name.length)
    }

    @Test
    fun wrongVersionRejected() {
        val root = JsonObject()
        root.addProperty("v", 2)
        root.addProperty("n", "小美")
        val arr = JsonArray()
        arr.add(courseJson("课", 1, 1, 2))
        root.add("k", arr)
        assertNull("版本号不认识就拒绝", CoupleCode.decode(pack(root.toString())))
    }

    @Test
    fun missingCoursesArrayRejected() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        assertNull(CoupleCode.decode(pack(root.toString())))
    }

    @Test
    fun coursesArrayOfWrongTypeRejected() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        root.addProperty("k", "不是数组")
        assertNull(CoupleCode.decode(pack(root.toString())))
    }

    @Test
    fun nonObjectEntriesSkipped() {
        val root = JsonObject()
        root.addProperty("v", 1)
        root.addProperty("n", "小美")
        val arr = JsonArray()
        arr.add("字符串")
        arr.add(42)
        arr.add(courseJson("正常课", 1, 1, 2))
        root.add("k", arr)
        val p = CoupleCode.decode(pack(root.toString()))!!
        assertEquals(1, p.courses.size)
        assertEquals("正常课", p.courses[0].name)
    }

    @Test
    fun sameCodeDecodesIdenticallyTwice() {
        val code = CoupleCode.encode("小美", schedule(
            Course(
                id = "a", name = "确定性", teacher = "张", location = "教五",
                day = 3, startPeriod = 2, endPeriod = 4, weeks = (1..8).toList()
            )
        ))
        val a = CoupleCode.decode(code)!!
        val b = CoupleCode.decode(code)!!
        assertEquals(a, b)
        assertEquals("同一个课表每次生成的码也应一致", code, CoupleCode.encode("小美", schedule(
            Course(
                id = "a", name = "确定性", teacher = "张", location = "教五",
                day = 3, startPeriod = 2, endPeriod = 4, weeks = (1..8).toList()
            )
        )))
    }

    @Test
    fun partnerWeekHandlesLeapAcrossSemesterBoundary() {
        // 跨年：我的第 1 周在 2026-08-31，TA 起始 2026-09-14 → 我的第 1/2 周不在 TA 学期内
        assertNull(CoupleCode.partnerWeek("2026-08-31", "2026-09-14", 1))
        assertNull(CoupleCode.partnerWeek("2026-08-31", "2026-09-14", 2))
        assertEquals(1, CoupleCode.partnerWeek("2026-08-31", "2026-09-14", 3))
        // 我的第 20 周跨到 2027 年，换算仍正确
        assertEquals(18, CoupleCode.partnerWeek("2026-08-31", "2026-09-14", 20))
    }

    @Test
    fun weekOneAlignedWhenBothSameStart() {
        assertEquals(1, CoupleCode.partnerWeek("2026-08-31", "2026-08-31", 1))
        assertEquals(16, CoupleCode.partnerWeek("2026-08-31", "2026-08-31", 16))
        assertEquals(53, CoupleCode.partnerWeek("2026-08-31", "2026-08-31", 53))
    }

    @Test
    fun invalidWeekInputIsClamped() {
        // myWeek 越界：不崩，返回可用的周次
        val w0 = CoupleCode.partnerWeek("2026-08-31", "", 0)
        assertTrue("0 周夹到合法范围", w0 != null && w0 in 1..53)
        val w99 = CoupleCode.partnerWeek("2026-08-31", "", 99)
        assertTrue("99 周夹到合法范围", w99 != null && w99 in 1..53)
    }

    @Test
    fun noTokenInLongTextIsNull() {
        assertNull(CoupleCode.decode("x".repeat(CoupleCode.MAX_TEXT_LENGTH + 1)))
        assertNull(CoupleCode.normalize("x".repeat(CoupleCode.MAX_TEXT_LENGTH + 1)))
    }

    @Test
    fun tokenWithIllegalBase64CharsRejected() {
        assertNull(CoupleCode.decode("NJFUCP1:!!!!!!!!"))
        assertNull(CoupleCode.decode("NJFUCP1:abc def ghi"))
    }
}
