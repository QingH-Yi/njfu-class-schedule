package com.njfu.schedule

import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

class CampusTest {
    private val today = LocalDate.of(2026,12,27)
    private val base = CampusQuery("local", today, "xz", "0708")

    @Test fun capabilitiesAndShortcutsStayOnDevice() {
        fun route(q: String) = planCampusQuery(q, base, today)
        listOf("ni neng gan shen me", "你能做什么？", "你能查什么", "有哪些功能", "help").forEach {
            assertEquals("capabilities", route(it).action)
        }
        val routes = campusExamples.values.flatten().map { route(it).action }.toSet()
        assertTrue(routes.containsAll(campusToolNames.values))
        assertTrue(routes.none { it in setOf("help", "write", "capabilities") })
        campusToolNames.forEach { (tool, action) -> assertEquals(action, route(tool).action) }
        assertEquals("lookup", route("教师课表 张老师").action)
        assertEquals("write", route("帮我预约班车").action)
        assertEquals("leaveNews", route("请假通知").action)
        assertEquals("summary", route("本月消费统计").action)
    }

    @Test fun fullToolDirectoryAndFormRouting() {
        val tools = campusToolNames.keys + campusTasks.map { it.tool } + setOf("njfu_login_begin","njfu_login_verify")
        assertEquals(36, tools.size)
        assertFalse("task" in plannerActions)
        campusTasks.forEach {
            val query = planCampusQuery(it.tool, base, today)
            assertEquals("write",query.action)
            assertEquals(it.tool, taskFor(query.keyword)?.tool)
            assertEquals(it, taskFor(it.title))
        }
        assertEquals("leave",planCampusQuery("请假进度",base,today).action)
        assertEquals("write",planCampusQuery("我想明天请假",base,today).action)
        assertEquals("status",planCampusQuery("njfu-mcp Skill 能使用吗",base,today).action)
        assertEquals("report_back",taskFor("我要销假")?.op)
        assertEquals("extend",taskFor("我要续假")?.picker)
        assertEquals("join_waitlist",taskFor("加入羽毛球候补")?.op)
        assertEquals("book_regular",taskFor("帮我预约班车")?.op)
        assertEquals("cancel",taskFor("帮我取消班车预约")?.op)
    }

    @Test fun classroomAndFollowUp() {
        val first = planCampusQuery("明天白马第3-4节四号楼空教室", base, today)
        assertEquals(CampusQuery("rooms", today.plusDays(1), "bm", "0304", "四号楼"), first)
        val second = planCampusQuery("后天晚上呢", base, today, first)
        assertEquals(first.copy(date = today.plusDays(2), slot = "091011"), second)
        assertEquals("", planCampusQuery("第12节空教室", base, today).slot)
        assertEquals("0304", defaultSlot("xz", LocalTime.of(9, 44)))
        assertEquals("0102", defaultSlot("bm", LocalTime.of(9, 44)))
    }

    @Test fun campusIntentBoundaries() {
        fun action(q: String) = planCampusQuery(q, base, today).action
        assertEquals("grades",action("成绩"))
        assertEquals("grades",action("考试成绩"))
        assertEquals("selection",action("用njfu_jw_selection查一下"))
        assertEquals("exams",action("帮我查一下考试安排"))
        assertEquals("help",action("考试应该怎么复习"))
        assertEquals("status",action("njfu-mcp"))
        assertEquals("account",action("njfu_login_begin"))
        assertEquals("powerWeb", action("宿舍电费余额"))
        assertEquals("powerWeb", action("查电费"))
        assertEquals("powerWeb", action("宿舍余电还能用几天"))
        assertEquals("electricity", action("最近一个月电费缴费记录"))
        assertEquals("write", action("帮我充电费"))
        assertEquals("bills", action("查一下饭卡消费"))
        assertEquals("balance", action("一卡通余额"))
        assertEquals("map", action("打开校园地图"))
        val map = planCampusQuery("淮安图书馆怎么走", base, today)
        assertEquals("ha", map.campus)
        assertEquals("图书馆", map.keyword)
        assertEquals("help", action("查外卖"))
        assertEquals("write", action("帮我请假"))
        assertEquals("leave", action("请假批了吗"))
        assertEquals("local", action("明天上什么课"))
        assertEquals("schedule", action("教务课表"))
        assertEquals("森林生态学", planCampusQuery("找书《森林生态学》", base, today).keyword)
    }

    @Test fun mondayFollowsSchoolWeekSettingAndHidesNotes() {
        val c = Course("1", "植物学", "陈老师", "新庄校区四号楼4512", 1, 1, 2, listOf(18), note = "私密")
        val s = Schedule(courses = listOf(c))
        val monday = today.plusDays(1)
        val reply = localDay(s, today, monday, 17, false)
        assertTrue(reply.contains("植物学"))
        assertTrue(reply.contains("四号楼4512"))
        assertFalse(reply.contains("私密"))
        assertFalse(reply.contains("新庄校区"))
        assertFalse(localDay(s, today, monday, 17, true).contains("植物学"))
        assertTrue(localDay(s, today, monday, 18, true).contains("植物学"))
    }
}
