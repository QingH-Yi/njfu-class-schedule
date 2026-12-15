package com.njfu.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimetableLayoutTest {
    @Test
    fun gridSeparatesRoomNumbersAndOmitsCampusLabels() {
        assertEquals("教五楼\n50109", shortCourseLocation("教五楼 50109", roomOnNextLine = true))
        assertEquals("四号楼\n4512", shortCourseLocation("白马校区四号楼白马校区4512", roomOnNextLine = true))
        assertEquals("四号楼\n4512", shortCourseLocation("白马校区四号楼 白马校区 4512", roomOnNextLine = true))
        assertEquals("四号楼4512", shortCourseLocation("白马校区四号楼白马校区4512"))
        assertEquals("在线教学", shortCourseLocation("新庄校区在线教学", roomOnNextLine = true))
    }

    @Test
    fun partialOverlapFollowsOnlyTheSharedPeriods() {
        val own = Course("own", "自己的课", "", "", 1, 1, 3, listOf(7))
        val partner = Course("partner", "对方的课", "", "", 1, 3, 4, listOf(7))
        val otherWeek = Course("faded", "非本周课程", "", "", 1, 4, 5, listOf(8))

        val segments = timetableDaySegments(listOf(own), listOf(otherWeek), listOf(partner), 11)
        assertEquals(
            listOf(
                TimetableSegment(1, 2, own, emptyList(), false),
                TimetableSegment(3, 1, own, listOf(partner), false),
                TimetableSegment(4, 1, null, listOf(partner), false),
                TimetableSegment(5, 1, otherWeek, emptyList(), true),
                TimetableSegment(6, 6, null, emptyList(), false)
            ),
            segments
        )
    }

    @Test
    fun twelfthPeriodSurvivesSharingAndAppearsInGrid() {
        val course = Course("p12", "实验", "", "", 1, 11, 12, listOf(7))
        val partner = CoupleCode.decode(CoupleCode.encode("TA", Schedule(courses = listOf(course))))
        assertEquals(12, partner?.courses?.single()?.endPeriod)
        val final = timetableDaySegments(listOf(course), emptyList(), emptyList(), 12).last()
        assertEquals(11, final.start)
        assertEquals(2, final.span)
        assertTrue(final.own == course)
    }
}
