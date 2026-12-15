package com.njfu.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 节次分组、周次输入与一周起点的纯函数回归。 */
class ScheduleMathTest {

    @Test
    fun slotsToRunsKeepsGapsAndSortsDays() {
        val selected = setOf(7 to 11, 1 to 5, 1 to 1, 2 to 2, 1 to 2, 1 to 6)
        assertEquals(
            listOf(Triple(1, 1, 2), Triple(1, 5, 6), Triple(2, 2, 2), Triple(7, 11, 11)),
            slotsToRuns(selected)
        )
        assertEquals(emptyList<Triple<Int, Int, Int>>(), slotsToRuns(emptySet()))
    }

    @Test
    fun editedWeeksDistinguishInvalidInputFromWholeTerm() {
        assertEquals(emptyList<Int>(), parseEditedWeeks("  "))
        assertEquals(listOf(1, 3, 5, 8, 10, 53), parseEditedWeeks("第1～5单周，10-8双、53"))
        assertEquals(listOf(1, 2, 3, 18), parseEditedWeeks("1 - 3, 18, 3"))
        for (bad in listOf("0", "54", "1-54", "2-5,99", "1-", "1,,3", "abc", "1x3", "2单周", "1-2147483647")) {
            assertNull(bad, parseEditedWeeks(bad))
        }
    }

    @Test(timeout = 2000)
    fun importedWeekRangesAreClippedBeforeExpansion() {
        assertEquals(listOf(52, 53), parseWeekNumbers("2147483647-52"))
        assertEquals(listOf(51, 53), parseWeekNumbers("51-2147483647", oddOnly = true))
        assertEquals(emptyList<Int>(), parseWeekNumbers("54-2147483647"))
    }

    @Test
    fun campusHighlightChangesAtClassBoundaries() {
        val start = java.time.LocalTime.of(8, 0)
        assertEquals(1, nowPeriodIndex("xz", start))
        assertEquals(-1, nowPeriodIndex("bm", start))
        assertEquals(1, nowPeriodIndex("bm", start.plusMinutes(30)))
        assertEquals(-1, nowPeriodIndex("xz", start.plusMinutes(45)))
        assertEquals(2, nowPeriodIndex("ha", start.plusMinutes(55)))
    }

    @Test
    fun lastWeekHasSevenDatesForBothWeekStarts() {
        for (sunday in listOf(false, true)) {
            val dates = weekDates("2026-08-31", 53, startSunday = sunday)
            val first = java.time.LocalDate.of(2027, 8, if (sunday) 29 else 30)
            assertEquals((0L..6L).map { first.plusDays(it) }, dates)
        }
    }

    // ---------- 一周起点（周一 / 周日）的日期排列 ----------

    @Test
    fun weekDatesMondayStartRunsMondayToSunday() {
        // 第 1 周，termStartMonday = 2026-08-31（周一）
        val d = weekDates("2026-08-31", 1, startSunday = false)
        assertEquals(java.time.LocalDate.of(2026, 8, 31), d[0])  // 周一
        assertEquals(java.time.DayOfWeek.MONDAY, d[0]!!.dayOfWeek)
        assertEquals(java.time.DayOfWeek.SUNDAY, d[6]!!.dayOfWeek)
        assertEquals(java.time.LocalDate.of(2026, 9, 6), d[6])   // 周日
    }

    @Test
    fun weekDatesSundayStartRunsSundayToSaturday() {
        // 周日起点：第 1 周第一天应是【本周之前的周日】= 2026-08-30（不是下个周日 9/6）
        val d = weekDates("2026-08-31", 1, startSunday = true)
        assertEquals("周日起点第一列应是本周周日 8/30", java.time.LocalDate.of(2026, 8, 30), d[0])
        assertEquals(java.time.DayOfWeek.SUNDAY, d[0]!!.dayOfWeek)
        assertEquals(java.time.DayOfWeek.SATURDAY, d[6]!!.dayOfWeek)
        assertEquals(java.time.LocalDate.of(2026, 9, 5), d[6])   // 周六
    }

    @Test
    fun weekDatesSundayStartIsSevenConsecutiveDays() {
        // 周日起点也必须是连续 7 天（旧实现旋转数组导致列内日期错位）
        val d = weekDates("2026-08-31", 3, startSunday = true)
        for (i in 0..5) {
            assertEquals("第 $i 与 ${i + 1} 天应相邻", d[i]!!.plusDays(1), d[i + 1])
        }
    }
}
