package com.njfu.schedule

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Repository.editCourse 的回归：整周安排（实习/实验/设计，day=0）
 * 设了具体时段 → 变成普通课（进上面的网格）；不设 → 保持整周。
 * 编辑弹窗现在对 day=0 也显示时段选择器，这条逻辑必须稳。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RepositoryEditTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun internCourse() = Course(
        id = "i1", name = "专业实习", teacher = "蒋小川", location = "",
        day = 0, startPeriod = 1, endPeriod = 11, weeks = listOf(7, 8, 9)
    )

    @Before
    fun setup() {
        Repository.init(ctx)
        Repository.saveSchedule(Schedule("2026-2027-1", "2026-08-31", "xz", listOf(internCourse())))
    }

    @Test
    fun credentialsSurviveScheduleRefresh() {
        // 用户报"更新后账号密码要保存"：覆盖安装/重抓（replaceCourses）都不能碰账号密码设置。
        Repository.user = "20240001"
        Repository.pass = "secret123"
        Repository.savedPass = true
        // 模拟更新后重新抓取：整表覆盖
        Repository.replaceCourses(
            listOf(Course("n1", "新抓的课", "老师", "", 2, 1, 2, listOf(1, 2))),
            "2026-2027-1", keepEdited = false
        )
        assertEquals("账号应保留", "20240001", Repository.user)
        assertEquals("密码应保留", "secret123", Repository.pass)
        assertTrue("保存密码开关应保留", Repository.savedPass)
        assertTrue("凭据仍可用（自动更新依赖它）", Repository.hasCredentials())
    }

    @Test
    fun internWithSlotsBecomesNormalCourse() {
        // 给整周实习选了 周三 第3-4节 → 应变成 day=3 的普通课，不再有 day=0
        Repository.editCourse(
            internCourse(), name = "专业实习", teacher = "蒋小川", location = "实验楼-201",
            slots = listOf(Triple(3, 3, 4)), weeks = listOf(7, 8, 9),
            onlyThisWeek = false, currentWeek = 7
        )
        val courses = Repository.loadSchedule().courses
        assertTrue("不该再有整周安排", courses.none { it.day == 0 })
        val c = courses.single()
        assertEquals(3, c.day)
        assertEquals(3, c.startPeriod)
        assertEquals(4, c.endPeriod)
        assertEquals("实验楼-201", c.location)
        assertTrue("改过应标 edited", c.edited)
    }

    @Test
    fun internWithoutSlotsStaysWholeWeek() {
        // 不选时段 → 保持 day=0 整周，只改名字/老师
        Repository.editCourse(
            internCourse(), name = "专业实习(改)", teacher = "蒋小川", location = "",
            slots = emptyList(), weeks = listOf(7, 8, 9),
            onlyThisWeek = false, currentWeek = 7
        )
        val c = Repository.loadSchedule().courses.single()
        assertEquals(0, c.day)
        assertEquals("专业实习(改)", c.name)
        assertEquals(1, c.startPeriod)
        assertEquals(11, c.endPeriod)
    }

    @Test
    fun internMultipleSlotsSplitIntoMultipleCourses() {
        // 选两个不连续时段 → 拆成两条普通课
        Repository.editCourse(
            internCourse(), name = "专业实习", teacher = "蒋小川", location = "",
            slots = listOf(Triple(1, 1, 2), Triple(5, 7, 8)), weeks = listOf(9),
            onlyThisWeek = false, currentWeek = 9
        )
        val courses = Repository.loadSchedule().courses
        assertEquals(2, courses.size)
        assertFalse(courses.any { it.day == 0 })
        assertTrue(courses.any { it.day == 1 && it.startPeriod == 1 && it.endPeriod == 2 })
        assertTrue(courses.any { it.day == 5 && it.startPeriod == 7 && it.endPeriod == 8 })
    }

    @Test
    fun editCourseUpdatesCreditAndSameNameSync() {
        Repository.init(ctx)
        Repository.saveSchedule(Schedule("2026-2027-1", "2026-08-31", "xz", listOf(
            Course("c1", "高数", "张三", "101", 1, 1, 2, (1..16).toList()),
            Course("c2", "高数", "张三", "202", 3, 3, 4, (1..16).toList())
        )))
        val s = Repository.loadSchedule()
        val target = s.courses.first { it.id == "c1" }
        // 编辑弹窗路径：slots 留空 = 只改名称/师/室/学分，不动各节自己的时段
        Repository.editCourseSameName(
            target, name = "高数", teacher = "张三", location = "101", credit = "4.5",
            slots = emptyList(), weeks = (1..16).toList(),
            onlyThisWeek = false, currentWeek = 7
        )
        val after = Repository.loadSchedule().courses
        assertEquals("两节都在", 2, after.size)
        assertEquals("学分写回", "4.5", after.first { it.id == "c1" }.credit)
        assertEquals("同名同步学分", "4.5", after.first { it.id == "c2" }.credit)
        // 清空学分框保存 = 清掉学分
        val t2 = after.first { it.id == "c1" }
        Repository.editCourse(
            t2, name = "高数", teacher = "张三", location = "101", credit = "",
            slots = listOf(Triple(1, 1, 2)), weeks = (1..16).toList(),
            onlyThisWeek = false, currentWeek = 7
        )
        val after2 = Repository.loadSchedule().courses
        assertTrue("清空保存应清掉学分", after2.first { it.id == "c1" }.credit.isNullOrEmpty())
    }

    @Test
    fun singleWeekSyncOnlyChangesSelectedWeeksMetadata() {
        val monday = Course("a", "高数", "张三", "A", 1, 1, 2, listOf(7, 8), note = "练习", credit = "3")
        val friday = monday.copy(id = "b", day = 5, location = "B", note = "测验")
        Repository.saveSchedule(Schedule(courses = listOf(monday, friday)))
        Repository.editCourseSameName(
            monday, "数学", "李四", "C", "4",
            slots = listOf(Triple(1, 1, 2), Triple(5, 1, 2)),
            weeks = listOf(8), onlyThisWeek = true, currentWeek = 8
        )
        val courses = Repository.loadSchedule().courses
        val original = courses.filter { it.weeks == listOf(7) }
        assertEquals(listOf("A", "B"), original.map { it.location })
        assertTrue(original.all { it.name == "高数" && it.teacher == "张三" && it.credit == "3" && it.edited })
        val edited = courses.filter { it.weeks == listOf(8) }
        assertEquals(listOf("练习", "测验"), edited.map { it.note })
        assertTrue(edited.all { it.name == "数学" && it.teacher == "李四" && it.credit == "4" })
    }

    @Test
    fun outsideWeekCourseDoesNotTargetNamesakes() {
        val other = internCourse().copy(weeks = listOf(9))
        val active = listOf(other.copy(id = "a", weeks = listOf(7)), other.copy(id = "b", weeks = listOf(7)))
        assertTrue(sameNameCoursesThisWeek(Schedule(courses = active + other), other, 7).isEmpty())
    }

    @Test
    fun regularClassSyncPreservesTheWholeWeekArrangementOfTheSameName() {
        val intern = internCourse()
        val timed = intern.copy(id = "timed", day = 3, endPeriod = 2)
        Repository.saveSchedule(Schedule(courses = listOf(intern, timed)))
        Repository.editCourseSameName(
            timed, "专业实习", "蒋小川", "新教室", slots = listOf(Triple(3, 1, 2)),
            weeks = timed.weeks, onlyThisWeek = false, currentWeek = 7
        )
        val classes = Repository.loadSchedule().courses
        assertEquals(intern.weeks, classes.single { it.isIntern }.weeks)
        assertEquals("新教室", classes.single { it.day == 3 }.location)
    }

    @Test
    fun movingOneWeekUsesNewPeriodTimeOnlyInThatWeek() {
        val c = Course("a", "高数", "", "", 1, 1, 2, listOf(1, 2), "08:05", "09:45")
        Repository.saveSchedule(Schedule(termStartMonday = "2026-08-31", courses = listOf(c)))
        Repository.editCourse(
            c, "高数", "", "", slots = listOf(Triple(1, 3, 4)), weeks = listOf(2),
            onlyThisWeek = true, currentWeek = 2
        )
        val calendar = IcsExport.buildIcs(Repository.loadSchedule(), "xz")
        assertTrue("其余周次仍保留原课的具体时间", "DTSTART:20260831T080500" in calendar)
        assertTrue("新节次按校区计算开始时间", "DTSTART:20260907T100000" in calendar)
        assertTrue("新节次按校区计算结束时间", "DTEND:20260907T114000" in calendar)
    }

    @Test
    fun overlappingDuplicatesKeepNoteAndAllTermCoverage() {
        val original = internCourse().copy(weeks = emptyList())
        val duplicate = original.copy(id = "copy", weeks = listOf(8), note = "带工具")
        val merged = unionSameSlotCourses(listOf(original, duplicate)).single()
        assertTrue(merged.weeks.isEmpty())
        assertEquals("带工具", merged.note)
    }

    @Test
    fun automaticWeekIncludesSundayOnEitherWeekStart() {
        Repository.weekOverride = 0
        val sunday = java.time.LocalDate.of(2026, 9, 6)
        for (startsSunday in listOf(false, true)) {
            Repository.weekStartSunday = startsSunday
            val week = resolveCurrentWeek("2026-08-31", sunday)
            assertEquals(if (startsSunday) 2 else 1, week)
            assertTrue(sunday in weekDates("2026-08-31", week, startsSunday))
        }
    }

    @Test
    fun automaticWeekStaysInsidePager() {
        Repository.weekOverride = 0
        assertEquals(53, resolveCurrentWeek("2026-08-31", java.time.LocalDate.of(2028, 1, 1)))
        assertEquals(1, resolveCurrentWeek("2026-08-31", java.time.LocalDate.of(2026, 8, 16)))
    }
}
