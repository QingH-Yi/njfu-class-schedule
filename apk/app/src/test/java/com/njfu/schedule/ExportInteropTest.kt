package com.njfu.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ICS 日历导出回归（ZFClassTable2ICS 思路）：
 * 每门课 × 每周一个事件，时间由三校区作息换算。
 */
class ExportInteropTest {

    private val schedule = Schedule(
        term = "2026-2027-1",
        termStartMonday = "2026-08-31",
        campus = "xz",
        courses = listOf(
            Course(id = "a", name = "高等数学", teacher = "张三", location = "教五楼 50320",
                day = 1, startPeriod = 1, endPeriod = 2, weeks = (1..16).toList()),
            Course(id = "b", name = "体育,④", teacher = "", location = "",
                day = 5, startPeriod = 3, endPeriod = 4, weeks = listOf(1, 3, 5, 7, 9)),
            // 整周实习：ICS 不导出（网格交换格式没有"整周"这个位置）
            Course(id = "c", name = "专业实习", teacher = "李四", location = "",
                day = 0, startPeriod = 1, endPeriod = 11, weeks = listOf(17, 18), kind = "intern")
        )
    )

    @Test
    fun icsExpandsEachWeekToAnEvent() {
        val ics = IcsExport.buildIcs(schedule, "xz")
        assertTrue(ics.startsWith("BEGIN:VCALENDAR"))
        assertTrue(ics.endsWith("END:VCALENDAR\r\n"))
        // 高数 16 周 + 体育 5 周 = 21 个事件（整周实习不生成）
        assertEquals(21, Regex("BEGIN:VEVENT").findAll(ics).count())
        // 第一周周一（2026-08-31）第 1-2 节（新庄 08:00-09:40）
        assertTrue("DTSTART:20260831T080000" in ics)
        assertTrue("DTEND:20260831T094000" in ics)
        // UID 按课×周唯一
        assertTrue("UID:a-w1@njfu-class-schedule" in ics)
        assertTrue("UID:a-w16@njfu-class-schedule" in ics)
    }

    @Test
    fun icsEscapesCommasAndSemicolons() {
        val s = Schedule("2026-2027-1", "2026-08-31", "xz", listOf(
            Course("d", "课;名,测试", "师", "教101", 2, 1, 2, listOf(3))
        ))
        val ics = IcsExport.buildIcs(s, "xz")
        assertTrue("SUMMARY:课\\;名\\,测试" in ics)
        // 第 3 周周二 = 2026-09-15（第一周周一 2026-08-31 + (3-1)*7 + 1 天）
        assertTrue("DTSTART:20260915T080000" in ics)
    }

    @Test
    fun icsBadTermStartYieldsEmpty() {
        assertEquals("", IcsExport.buildIcs(Schedule("t", "bad-date", "xz", emptyList()), "xz"))
    }
}
