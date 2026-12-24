package com.njfu.schedule

import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit

internal data class HomeLesson(val course: Course, val date: LocalDate, val start: LocalTime, val end: LocalTime)
internal data class HomeWeekPlan(
    val week: Int?,
    val todayCourses: List<Course> = emptyList(),
    val lesson: HomeLesson? = null,
    val active: Boolean = false,
    val emptyText: String = ""
)

/** A teaching week is the same seven-date row as the timetable, never a rolling seven-day window. */
internal fun homeWeekPlan(
    schedule: Schedule, today: LocalDate, now: LocalTime, sundayFirst: Boolean, weekOverride: Int = 0
): HomeWeekPlan {
    val firstMonday = runCatching { LocalDate.parse(schedule.termStartMonday) }.getOrNull()
    val weekOne = firstMonday?.let { if (sundayFirst) it.minusDays(1) else it }
    val days = weekOne?.let { ChronoUnit.DAYS.between(it, today) }
    val week = when {
        // A manual correction supersedes the calculated week. Without one, don't clamp
        // a date before the term/after the supported calendar to week 1/53 like the pager.
        weekOverride in 1..53 -> weekOverride
        days != null && days in 0L until 53L * 7 -> (days / 7 + 1).toInt()
        else -> null
    }
    if (schedule.courses.isEmpty()) return HomeWeekPlan(week, emptyText = "导入第一张课表")
    if (week == null) return HomeWeekPlan(null, emptyText = if (days == null) "请核对学期起始日期" else "当前日期不在教学周内")

    // The editor's "留空表示全学期" is intentional. In the absence of an explicit end
    // date use the same 20-week default as calendar export/week selection. If a real
    // row names a later teaching week, honor it rather than imposing a 20-week limit.
    val lastRecordedWeek = schedule.courses.asSequence().flatMap { it.weeks.asSequence() }
        .filter { it in 1..53 }.maxOrNull() ?: 0
    if (week > maxOf(20, lastRecordedWeek)) return HomeWeekPlan(null, emptyText = "当前日期超出课表周次")
    // The importer flags missing weeks for review, whereas the editor stores its
    // explicit all-term selection as empty weeks + edited. Notes do not set edited.
    val weekCourses = schedule.courses.filter { week in it.weeks || (it.weeks.isEmpty() && it.edited) }
    val day = today.dayOfWeek.value
    val todaysCourses = weekCourses.filter { it.day == day || it.day == 0 && day <= 5 }.sortedBy { it.startPeriod }
    val firstDay = today.minusDays((if (sundayFirst) day % 7 else day - 1).toLong())
    val periods = CampusTimes.times(schedule.campus)
    fun time(value: String): LocalTime? = runCatching {
        LocalTime.parse(value.trim().let { if (it.indexOf(':') == 1) "0" + it else it })
    }.getOrNull()
    var unverifiedTime = false
    val lessons = weekCourses.mapNotNull { c ->
        if (c.day !in 1..7) return@mapNotNull null // weekly internships/labs have no fixed lesson
        val date = firstDay.plusDays((if (sundayFirst) c.day % 7 else c.day - 1).toLong())
        val start = time(c.startTime.ifBlank { periods[c.startPeriod]?.first.orEmpty() })
        val end = time(c.endTime.ifBlank { periods[c.endPeriod]?.second.orEmpty() })
        if (start == null || end == null || end <= start) {
            if (date >= today) unverifiedTime = true
            null
        } else HomeLesson(c, date, start, end)
    }
    val lesson = lessons.asSequence().filter { it.date > today || it.date == today && now < it.end }
        .minWithOrNull(compareBy<HomeLesson> { it.date }.thenBy { it.start }.thenBy { it.end }.thenBy { it.course.id })
    val emptyText = when {
        lesson != null -> ""
        unverifiedTime -> "部分课程时间待核对"
        schedule.courses.any { it.weeks.isEmpty() && !it.edited && it.day in 1..7 } -> "有课程未注明周次，请核对课表"
        lessons.isNotEmpty() && weekCourses.any { it.day == 0 } -> "本周按节次课程已结束，另有整周安排"
        lessons.isNotEmpty() -> "本周课程已结束"
        weekCourses.any { it.day == 0 } -> "本周有整周安排，无按节次课程"
        else -> "本周暂无课程"
    }
    return HomeWeekPlan(week, todaysCourses, lesson, lesson != null && lesson.date == today && now >= lesson.start, emptyText)
}
