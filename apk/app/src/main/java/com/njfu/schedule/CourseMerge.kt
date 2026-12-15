package com.njfu.schedule

/**
 * 同名课程的纯逻辑：① 竖向相邻合并（显示用，不改数据）；② 本周同名课查找（编辑联动用）。
 * 全部不碰 Android / SharedPreferences，方便单测。
 */

/**
 * 把一天里"同名且上下相邻（上一节结束正好接下一节开始）"的课合并成一个跨节大格。
 * 仅用于【显示】；节次跨到末段。老师、教室或显示信息不同时保留各自的课卡。
 *
 * 例：高数 1-2 节 + 高数 3-4 节（同名、紧挨着）→ 合成一个 1-4 节的大格。
 * 中间有空档（如 1-2 与 5-6）或名字不同则不合。
 */
fun mergeSameNameVertical(dayCourses: List<Course>): List<Course> {
    if (dayCourses.size < 2) return dayCourses
    val sorted = dayCourses.sortedWith(compareBy({ it.startPeriod }, { it.endPeriod }))
    val out = ArrayList<Course>(sorted.size)
    for (c in sorted) {
        val last = out.lastOrNull()
        if (last != null &&
            last.day == c.day &&
            last.name.trim() == c.name.trim() &&
            last.teacher.trim() == c.teacher.trim() &&
            last.location.trim() == c.location.trim() &&
            last.note.orEmpty() == c.note.orEmpty() &&
            last.endPeriod + 1 == c.startPeriod
        ) {
            out[out.size - 1] = last.copy(endPeriod = c.endPeriod, endTime = c.endTime)
        } else {
            out.add(c)
        }
    }
    return out
}

/**
 * 本周内与 target 同名的所有课（同名判定：去首尾空格后完全相等）。
 * 用于编辑联动：改一节 → 本周所有同名课一起改。
 * 普通课、整周实习、整周实验各自联动，防止保存普通课时段时覆盖没有节次的整周安排。
 * 周次为空的课视为全学期、总是命中。
 */
fun sameNameCoursesThisWeek(schedule: Schedule, target: Course, week: Int): List<Course> {
    val key = target.name.trim()
    // 非所选周的课仍可打开详情，但不能联动修改这一周的其他同名课。
    if (key.isEmpty() || (target.weeks.isNotEmpty() && week !in target.weeks)) return emptyList()
    return schedule.courses.filter {
        it.name.trim() == key && it.isIntern == target.isIntern && it.isLab == target.isLab &&
            (it.weeks.isEmpty() || week in it.weeks)
    }
}

/**
 * 一组课程在本周的"完整时段集合"（用于联动编辑时把整门课的时段预填进选择器）。
 * 只取普通课（day != 0）；整周安排不占具体时段，忽略。
 */
fun unionSlots(courses: List<Course>): Set<Pair<Int, Int>> =
    courses.filter { it.day != 0 }
        .flatMap { c -> (c.startPeriod..c.endPeriod).map { c.day to it } }
        .toSet()

/** 课程的存储位置键：名称|星期|起始节（与 replaceCourses 的保留/匹配键一致） */
fun courseKeyOf(c: Course): String = "${c.name}|${c.day}|${c.startPeriod}"

/**
 * 多轮抓取结果合并（查缺补漏，不是重复劳动）：每一轮都是对同一页面的重新爬取，
 * 某轮漏掉/解析失败的课由其它轮补上。合并规则：
 *  ① 全键（名称|星期|起止节|老师|教室|类型|周次）完全相同的条目只留一条；
 *  ② 同位置但周次为子集的条目由 unionSameSlotCourses 并集归一。
 * term 取第一个非空的。
 */
fun unionRoundResults(results: List<ParseResult>): ParseResult {
    if (results.size == 1) return results[0]
    val term = results.firstOrNull { it.term.isNotEmpty() }?.term ?: ""
    val termCode = JwxtParser.termCode(term)
    val matching = results.filter {
        it.term.isEmpty() || it.term == term || (termCode.isNotEmpty() && JwxtParser.termCode(it.term) == termCode)
    }
    val bySlot = matching.flatMap { it.courses }
        .groupBy { listOf(it.name, it.day, it.startPeriod, it.endPeriod, it.kind) }
    val resolved = bySlot.values.flatMap { courses ->
        courses.map { course ->
            val sameSlot = courses.filter { other ->
                sameCaptureRoom(course.location, other.location) &&
                    (course.weeks.isEmpty() || other.weeks.isEmpty() || course.weeks == other.weeks)
            }
            val verifiedSlot = sameSlot.filter { candidate ->
                course.location.isNotBlank() && candidate.location.isNotBlank() &&
                    course.weeks.isNotEmpty() && course.weeks == candidate.weeks
            }.takeIf { exact ->
                exact.isNotEmpty() && exact.all { a -> exact.all { b -> sameCaptureRoom(a.location, b.location) } }
            }.orEmpty()
            val candidates = verifiedSlot.ifEmpty {
                sameSlot.filter { course.teacher.isBlank() || it.teacher.isBlank() ||
                    JwxtParser.teacherNames(course.teacher).any { name -> name in JwxtParser.teacherNames(it.teacher) } }
            }
            val teacherLists = candidates.map { JwxtParser.teacherNames(it.teacher) }.filter(List<String>::isNotEmpty)
            val teacher = if (course.teacher.isBlank() && verifiedSlot.isEmpty()) {
                teacherLists.maxByOrNull { it.size }?.takeIf { longest ->
                    teacherLists.all { longest.containsAll(it) }
                }.orEmpty()
            } else {
                teacherLists.flatten().distinct()
            }
            course.copy(
                teacher = teacher.joinToString(","),
                location = verifiedSlot.firstOrNull()?.location ?: course.location.ifBlank {
                    candidates.map { it.location }.filter(String::isNotBlank).distinct().singleOrNull().orEmpty()
                },
                weeks = course.weeks.ifEmpty {
                    candidates.map { it.weeks }.filter(List<Int>::isNotEmpty).distinct().singleOrNull().orEmpty()
                },
                credit = course.credit ?: candidates.mapNotNull { it.credit }.distinct().singleOrNull()
            )
        }
    }
    val unmapped = matching.map { it.unmappedCells }.reduce(Set<String>::intersect)
    return ParseResult(term, unionSameSlotCourses(resolved), unmapped)
}

/**
 * 多轮爬到的学分合并（每轮查缺补漏）：某轮漏掉的课名由其它轮补上；
 * 同一课名多轮值冲突时取出现次数最多的（并列取先爬到的，不编造）。
 */
fun mergeCreditRounds(rounds: List<Map<String, String>>): Map<String, String> {
    if (rounds.isEmpty()) return emptyMap()
    val counts = HashMap<String, MutableMap<String, Int>>()
    for (r in rounds) for ((k, v) in r) {
        if (v.isEmpty()) continue
        counts.getOrPut(k) { LinkedHashMap() }.merge(v, 1) { a, b -> a + b }
    }
    val out = LinkedHashMap<String, String>()
    for ((k, m) in counts) {
        out[k] = m.entries.maxByOrNull { it.value }?.key ?: continue
    }
    return out
}

/**
 * 数据修复：同一位置（名称/星期/起止节/老师/教室/类型 全同）出现多条课时，合并成一条、周次取并集。
 *
 * 背景："仅本周"编辑/删除会在同位置拆出多条不同周次的课；旧版本 bug 或异常数据也可能产生
 * 重复条目。重复条目在课表网格里只会显示一条（另一条被重叠裁剪悄悄吞掉），看起来就是
 * "课程有时有、有时没有"。入库/加载时并成一条，显示层就稳定了。
 * 分周编辑产生的学分、备忘录差异也要保留，避免重新加载时被覆盖。
 */
fun unionSameSlotCourses(courses: List<Course>): List<Course> {
    if (courses.size < 2) return courses
    // 导入多轮的同一节课可能只在一轮有教师。周次和教室必须匹配，避免混入同名分组的教师。
    val teachersByMeeting = courses.filter { !it.edited && it.teacher.isNotBlank() }
        .groupBy(::teacherMeetingKey)
    val out = ArrayList<Course>(courses.size)
    val index = HashMap<String, MutableList<Int>>()
    for (course in courses) {
        val teacher = if (!course.edited && course.teacher.isBlank()) {
            teachersByMeeting[teacherMeetingKey(course)]?.map { it.teacher.trim() }
                ?.distinct()?.singleOrNull()
        } else null
        val c = if (teacher != null) course.copy(teacher = teacher) else course
        val slot = "${c.name.trim()}|${c.day}|${c.startPeriod}|${c.endPeriod}|" +
                "${c.teacher.trim()}|${c.location.trim()}|${c.kind}"
        val candidates = index.getOrPut(slot) { mutableListOf() }
        val at = candidates.firstOrNull { i ->
            val old = out[i]
            // 同一节课的历史重复记录可能只有一条带备注。只有周次分开时才保留各自的不同信息。
            (old.credit.orEmpty() == c.credit.orEmpty() && old.note.orEmpty() == c.note.orEmpty()) ||
                old.weeks.isEmpty() || c.weeks.isEmpty() || old.weeks.any { it in c.weeks }
        }
        if (at == null) {
            candidates.add(out.size)
            out.add(c)
        } else {
            val prev = out[at]
            out[at] = prev.copy(
                weeks = when {
                    prev.weeks.isEmpty() || c.weeks.isEmpty() -> emptyList()
                    prev.weeks == c.weeks -> prev.weeks
                    else -> (prev.weeks + c.weeks).distinct().sorted()
                },
                edited = prev.edited || c.edited,
                note = prev.note?.takeIf { it.isNotEmpty() } ?: c.note,
                credit = prev.credit?.takeIf { it.isNotEmpty() } ?: c.credit
            )
        }
    }
    return out
}

private fun teacherMeetingKey(c: Course) = listOf(
    c.name.trim(), c.day, c.startPeriod, c.endPeriod, c.location.trim(), c.kind, c.weeks.sorted()
)

