package com.njfu.schedule

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class HomeWeekScheduleTest {
    private val monday = LocalDate.of(2026, 12, 28) // the week crosses into a new year
    private fun c(id: String, day: Int, vararg weeks: Int, p: Int = 1) =
        Course(id, id, "", "", day, p, p, weeks.toList())
    private fun plan(days: Int, courses: List<Course>, clock: String = "08:00", sunday: Boolean = false,
                     overrideWeek: Int = 0, campus: String = "xz") =
        homeWeekPlan(Schedule(termStartMonday = monday.toString(), campus = campus, courses = courses),
            monday.plusDays(days.toLong()), LocalTime.parse(clock), sunday, overrideWeek)

    @Test fun emptyWeekDoesNotBorrowNextWeeksCourse() {
        val courses = listOf(c("mon", 1, 2))
        listOf(0, 3, 6).forEach {
            val current = plan(it, courses)
            assertNull(current.lesson)
            assertEquals("本周暂无课程", current.emptyText)
        }
        assertEquals("mon", plan(7, courses).lesson?.course?.id)
    }

    @Test fun startInclusiveEndExclusiveAndCurrentWeekCanFinish() {
        val courses = listOf(c("mon", 1, 1), c("next-mon", 1, 2))
        assertFalse(plan(0, courses, "07:59").active)
        assertTrue(plan(0, courses, "08:00").active)
        assertTrue(plan(0, courses, "08:44").active)
        for ((day, clock) in listOf(0 to "08:45", 1 to "08:00", 6 to "17:00")) {
            val ended = plan(day, courses, clock)
            assertNull(ended.lesson)
            assertEquals("本周课程已结束", ended.emptyText)
        }
    }

    @Test fun laterSameWeekIsNextAndExplicitTimesBeatPeriodOrder() {
        val courses = listOf(c("fri-late", 5, 1).copy(startTime="14:00", endTime="14:45"),
            c("fri-early", 5, 1, p=2).copy(startTime="9:00", endTime="9:45"))
        val friday = plan(2, courses).lesson!!
        assertEquals("fri-early", friday.course.id)
        assertEquals(LocalDate.of(2027, 1, 1), friday.date)
        assertEquals("fri-late", plan(4, courses, "09:45").lesson?.course?.id)
        assertFalse(plan(0, listOf(c("bm", 1, 1)), "08:15", campus="bm").active)
    }

    @Test fun anEndedMondayLectureDoesNotMarkAnOngoingWeekLongPlacementAsFinished() {
        val wed = plan(2, listOf(c("周一讲座", 1, 1), c("整周实习", 0, 1)), "12:00")
        assertNull(wed.lesson)
        assertEquals(listOf("整周实习"), wed.todayCourses.map { it.name })
        assertEquals("本周按节次课程已结束，另有整周安排", wed.emptyText)
    }

    @Test fun sundayFirstStartsNewWeekOnSundayNotSaturday() {
        val courses = listOf(c("sun", 7, 2))
        assertNull(plan(5, courses, sunday=true).lesson)
        val sunday = plan(6, courses, sunday=true)
        assertEquals(2, sunday.week)
        assertEquals("sun", sunday.lesson?.course?.id)
        assertNull(plan(6, courses, sunday=false).lesson)
        assertEquals("sun", plan(7, courses, sunday=false).lesson?.course?.id)
    }

    @Test fun noPhantomCoursesBeforeTermAfterItsLastCourseOrPastCalendarLimit() {
        val courses = listOf(c("sun", 7, 1), c("end", 1, 53))
        assertNull(plan(-1, courses).lesson)
        assertNull(plan(-1, courses).week)
        assertEquals("sun", plan(-1, courses, sunday=true).lesson?.course?.id)
        assertNull(plan(7, listOf(c("last", 1, 1))).lesson)
        assertNull(plan(53 * 7, courses).week)
        assertNull(plan(53 * 7, courses).lesson)
        assertEquals("override", plan(7, listOf(c("override", 1, 4)), overrideWeek=4).lesson?.course?.id)
    }

    @Test fun allTermMeansWeeklyButNotIndefinitelyDuringVacation() {
        val weekly = c("weekly", 1).copy(edited = true)
        assertEquals("weekly", plan(0, listOf(weekly)).lesson?.course?.id)
        assertEquals("weekly", plan(19 * 7, listOf(weekly)).lesson?.course?.id)
        assertNull(plan(20 * 7, listOf(weekly)).lesson)
        val extended = listOf(weekly, c("late", 2, 22))
        assertEquals("weekly", plan(21 * 7, extended).lesson?.course?.id)
        assertNull(plan(22 * 7, extended).lesson)
    }

    @Test fun untimedWeeklyItemsAndUnusableClockTimesArentNextLessons() {
        val unknown = plan(0, listOf(c("unknown-import", 1)))
        assertNull(unknown.lesson)
        assertTrue(unknown.emptyText.contains("未注明周次"))
        assertTrue(unknown.todayCourses.isEmpty())
        val allWeek = plan(0, listOf(c("intern", 0, 1)))
        assertNull(allWeek.lesson)
        assertEquals(1, allWeek.todayCourses.size)
        assertTrue(allWeek.emptyText.contains("整周安排"))
        val badTime = plan(0, listOf(c("bad", 1, 1).copy(startTime="unknown")))
        assertNull(badTime.lesson)
        assertTrue(badTime.emptyText.contains("时间待核对"))
    }
}
