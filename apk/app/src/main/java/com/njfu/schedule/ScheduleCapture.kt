package com.njfu.schedule

private val captureCampus = Regex("(?:新庄|白马|淮安|本部)校区")

internal fun sameCaptureRoom(a: String, b: String): Boolean {
    if (a.isBlank() || b.isBlank()) return true
    val aCampus = captureCampus.findAll(a).map { it.value.replace("本部", "新庄") }.toSet()
    val bCampus = captureCampus.findAll(b).map { it.value.replace("本部", "新庄") }.toSet()
    if (aCampus.isNotEmpty() && bCampus.isNotEmpty() && aCampus != bCampus) return false
    fun room(value: String) = captureCampus.replace(value, "").filterNot(Char::isWhitespace)
    return room(a) == room(b)
}

/** 查验同一次导入的课表格、门户课表和学分浮层。 */
internal data class ScheduleCapture(
    val term: String,
    val rows: List<Row>,
    val unmappedCells: Int
) {
    data class Row(val course: Course, val missing: List<String>)

    val fieldSummary: String
        get() = rows.flatMap { it.missing }.groupingBy { it }.eachCount().entries
            .joinToString("、") { (field, count) -> "$field $count 条" }

    val needsReview: Boolean get() = unmappedCells > 0 || rows.any { "周次" in it.missing || "节次" in it.missing }

    companion object {
        fun verify(primary: ParseResult, secondaryHtml: List<String>): ScheduleCapture {
            val term = JwxtParser.termCode(primary.term)
            val pages = secondaryHtml.distinct().mapNotNull { html ->
                val parsed = JwxtParser.parseHtml(html)
                val pageTerm = JwxtParser.termCode(parsed?.term.orEmpty())
                if (term.isNotEmpty() && pageTerm.isNotEmpty() && term != pageTerm) null
                else parsed to JwxtParser.parseCredits(html)
            }
            val secondary = pages.flatMap { (page, _) -> page?.courses.orEmpty() }
            val courses = primary.courses.map { course ->
                val matches = secondary.filter { other ->
                    sameCourseName(course.name, other.name) && course.day == other.day &&
                        course.startPeriod == other.startPeriod && course.endPeriod == other.endPeriod &&
                        (course.weeks.isEmpty() || other.weeks.isEmpty() || course.weeks == other.weeks) &&
                        sameCaptureRoom(course.location, other.location)
                }.distinctBy { listOf(it.teacher, it.location, it.weeks, it.credit) }
                val primaryTeachers = JwxtParser.teacherNames(course.teacher)
                val exact = matches.filter { other ->
                    course.weeks.isNotEmpty() && course.weeks == other.weeks
                }.ifEmpty { matches }
                val evidence = when {
                    exact.size == 1 -> exact
                    course.weeks.isNotEmpty() && exact.all { it.weeks == course.weeks } &&
                        exact.all { a -> exact.all { b -> sameCaptureRoom(a.location, b.location) } } -> exact
                    else -> emptyList()
                }
                course.copy(
                    teacher = (primaryTeachers + evidence.flatMap { JwxtParser.teacherNames(it.teacher) })
                        .distinct().joinToString(","),
                    location = course.location.ifBlank {
                        evidence.map { it.location }.filter(String::isNotBlank).distinct().singleOrNull().orEmpty()
                    },
                    weeks = course.weeks.ifEmpty {
                        evidence.map { it.weeks }.filter(List<Int>::isNotEmpty).distinct().singleOrNull().orEmpty()
                    },
                    credit = course.credit ?: evidence.mapNotNull { it.credit }.distinct().singleOrNull()
                )
            }
            val creditValues = mergeCreditRounds(pages.map { it.second })
            val (withCredits, _) = Repository.assignCredits(creditValues, courses)
            return ScheduleCapture(primary.term, withCredits.map { course ->
                Row(course, buildList {
                    if (course.name.endsWith("...") || course.name.endsWith("…")) add("课名")
                    if (JwxtParser.teacherNames(course.teacher).isEmpty()) add("教师")
                    if (course.credit.isNullOrBlank()) add("学分")
                    if (course.day != 0 && course.location.isBlank()) add("教室")
                    if (course.weeks.isEmpty() || course.weeks.any { it !in 1..53 }) add("周次")
                    if (course.day !in 0..7 || course.startPeriod !in 1..12 ||
                        course.endPeriod !in course.startPeriod..12) add("节次")
                })
            }, primary.unmappedCells.size)
        }

        private fun sameCourseName(primary: String, secondary: String): Boolean {
            fun normalize(name: String) = name.replace('（', '(').replace('）', ')').filterNot(Char::isWhitespace)
            val a = normalize(primary)
            val b = normalize(secondary)
            val stem = b.removeSuffix("...").removeSuffix("…")
            return a == b || (stem != b && a.startsWith(stem))
        }
    }
}
