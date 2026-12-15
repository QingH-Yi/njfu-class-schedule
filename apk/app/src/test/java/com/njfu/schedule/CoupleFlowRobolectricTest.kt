package com.njfu.schedule

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 情侣课表的完整交互回归：绑定 → 叠加 → 开关 → 解除，以及无效码的报错路径。
 * 只验证"跑得通 / 状态对不对"，不验证像素。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoupleFlowRobolectricTest {

    @get:Rule
    val rule = createComposeRule()

    private lateinit var ctx: Context

    private val mySchedule = Schedule(
        term = "2026-2027-1",
        termStartMonday = "2026-08-31",
        campus = "xz",
        courses = listOf(
            Course(
                id = "own1", name = "数据挖掘", teacher = "王老师",
                location = "教五-101", day = 1, startPeriod = 1, endPeriod = 2,
                weeks = (1..16).toList()
            )
        )
    )

    private val partnerCode: String by lazy {
        CoupleCode.encode(
            "小美",
            Schedule(
                term = "2026-2027-1", termStartMonday = "2026-08-31", campus = "xz",
                courses = listOf(
                    Course(
                        id = "x", name = "线性代数", teacher = "李老师",
                        location = "教五-202", day = 2, startPeriod = 3, endPeriod = 4,
                        weeks = (1..16).toList()
                    )
                )
            )
        )
    }

    @Before
    fun seed() {
        ctx = ApplicationProvider.getApplicationContext()
        Repository.init(ctx)
        Repository.checkUpdate = false
        ReviewApi.enabledOverride = false   // 不真连投票服务器
        Repository.showTutorial = false
        Repository.weekOverride = 7
        Repository.autoUpdate = false
        Repository.clearPartner()
        Repository.saveSchedule(mySchedule)
    }

    private fun hasText(text: String): Boolean =
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** 点屏幕上真正可见的那个节点（pager 会组合相邻页，同 tag 节点不止一个） */
    private fun clickVisible(tag: String) {
        val nodes = rule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val idx = nodes.indexOfFirst { it.boundsInRoot.width > 0 && root.overlaps(it.boundsInRoot) }
        require(idx >= 0) { "屏幕上找不到可见节点：$tag" }
        rule.onAllNodesWithTag(tag)[idx].performClick()
    }

    /** 输入情侣码并点绑定（导入区在弹窗滚动区里，先滚到可见再操作） */
    private fun inputAndBind(code: String) {
        rule.onNodeWithTag("coupleImportField").performScrollTo()
        rule.waitForIdle()
        rule.onNodeWithTag("coupleImportField").performTextInput(code)
        rule.waitForIdle()
        rule.onNodeWithTag("coupleBind").performScrollTo()
        rule.waitForIdle()
        rule.onNodeWithTag("coupleBind").performClick()
        rule.waitUntil(3000) {
            rule.onAllNodesWithText("导入中…").fetchSemanticsNodes().isEmpty()
        }
        rule.waitForIdle()
    }

    @Test
    fun bindFromDialogShowsCoursesAndCanToggle() {
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        // 未绑定时爱心是空心，点开绑定弹窗
        assertFalse("未绑定时不该有图例条", hasText("情侣课表 · 粉色是 小美 的课"))
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()
        assertTrue("应打开情侣课表弹窗", hasText("导入 TA 的情侣码"))

        // 输入情侣码 → 绑定
        inputAndBind(partnerCode)

        // 绑定后：弹窗里出现"已绑定"，存储里有 TA 的课表
        assertTrue("应显示已绑定", hasText("小美 的课表"))
        val saved = Repository.partner()
        assertNotNull("TA 的课表应已保存", saved)
        assertEquals(1, saved!!.courses.size)
        assertEquals("线性代数", saved.courses[0].name)

        // 关闭弹窗，网格里出现 TA 的课
        rule.onAllNodesWithText("完成")[0].performClick()
        rule.waitForIdle()
        assertTrue("网格里应显示 TA 的课", hasText("❤️ 线性代数"))
        assertTrue("应出现图例条", hasText("情侣课表 · 粉色是 小美 的课"))

        // 爱心按钮关闭叠加
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()
        assertFalse("关闭后不显示 TA 的课", hasText("❤️ 线性代数"))
        assertTrue("自己的课不受影响", hasText("数据挖掘"))
    }

    @Test
    fun invalidCodeShowsErrorAndKeepsUnbound() {
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()

        inputAndBind("这是一段无效的聊天文字")

        assertTrue(
            "无效码应给出明确提示",
            hasText("情侣码无效：请确认完整复制了 NJFUCP1: 开头的一整段")
        )
        assertNull("无效码不该写入存储", Repository.partner())
        assertTrue("不该出现已绑定", !hasText("已绑定"))
    }

    @Test
    fun unbindClearsPartnerAndStopsOverlay() {
        Repository.savePartnerCode(partnerCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertTrue("初始应显示 TA 的课", hasText("❤️ 线性代数"))

        rule.onNodeWithTag("coupleButton").performClick()  // 已绑定 → 这是开关
        rule.waitForIdle()
        rule.onNodeWithTag("coupleButton").performClick()  // 再开回来
        rule.waitForIdle()

        // 点图例条进管理
        rule.onAllNodesWithText("管理")[0].performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("解除绑定")[0].performClick()
        rule.waitForIdle()
        assertTrue("应出现二次确认", hasText("确定解除绑定？"))

        // 先取消，不该清掉
        rule.onNodeWithTag("coupleUnbindCancel").performClick()
        rule.waitForIdle()
        assertNotNull("取消后仍应绑定", Repository.partner())

        // 再确认解除
        rule.onAllNodesWithText("解除绑定")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("coupleUnbindOk").performClick()
        rule.waitForIdle()
        assertNull("解除后应清空", Repository.partner())
        assertFalse("解除后关闭叠加", Repository.coupleView)

        rule.onAllNodesWithText("完成")[0].performClick()
        rule.waitForIdle()
        assertFalse("网格里不再有 TA 的课", hasText("❤️ 线性代数"))
        assertFalse("图例条消失", hasText("情侣课表 · 粉色是 小美 的课"))
    }

    @Test
    fun rebindReplacesPreviousPartner() {
        Repository.savePartnerCode(partnerCode)
        Repository.coupleView = true
        val newCode = CoupleCode.encode(
            "阿强",
            Schedule(
                term = "2026-2027-1", termStartMonday = "2026-08-31", campus = "xz",
                courses = listOf(
                    Course(
                        id = "z", name = "编译原理", teacher = "周老师",
                        location = "教九-101", day = 4, startPeriod = 1, endPeriod = 2,
                        weeks = (1..16).toList()
                    )
                )
            )
        )

        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onAllNodesWithText("管理")[0].performClick()
        rule.waitForIdle()
        inputAndBind(newCode)

        val p = Repository.partner()
        assertEquals("重新绑定应覆盖旧对象", "阿强", p?.name)
        assertEquals("编译原理", p?.courses?.first()?.name)
        assertTrue("新绑定出现在列表", hasText("阿强 的课表"))
    }

    @Test
    fun copyButtonPutsCodeOnClipboard() {
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitUntil(3000) {
            !rule.onNodeWithTag("coupleCopy").fetchSemanticsNode().config.contains(
                androidx.compose.ui.semantics.SemanticsProperties.Disabled
            )
        }
        rule.onNodeWithTag("coupleCopy").performClick()
        rule.waitForIdle()

        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
        assertTrue("剪贴板里应是情侣码", text.startsWith(CoupleCode.PREFIX))
        val decoded = CoupleCode.decode(text)
        assertNotNull("复制的码应可被解析", decoded)
        assertEquals("数据挖掘", decoded!!.courses.first().name)
    }

    @Test
    fun emptyScheduleDisablesShareAndShowsHint() {
        // 没有任何课程：不该让用户发出一个对方无法导入的码
        Repository.saveSchedule(mySchedule.copy(courses = emptyList()))
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()

        assertTrue("应提示先导入课表", hasText("导入课表后这里会生成你的情侣码"))
        assertTrue(
            "应说明情侣码还没有内容",
            hasText("你还没有课表，先去导入/添加课程，情侣码才有内容")
        )
        rule.onNodeWithTag("coupleCopy").assertIsNotEnabled()
        rule.onNodeWithTag("coupleShare").assertIsNotEnabled()
    }

    @Test
    fun partnerCourseOpensReadOnlyDetail() {
        Repository.savePartnerCode(partnerCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        clickVisible("partner:p0")
        rule.waitForIdle()
        assertTrue("应打开只读详情", hasText("小美 的课"))
        assertTrue(hasText("这是 TA 的课表内容，只读；不会影响你自己的课表。"))
        // 只读详情里不该出现编辑/删除入口
        assertFalse("不该有编辑按钮", hasText("编辑课程"))
        assertFalse("不该有删除按钮", hasText("删除课程"))
    }

    @Test
    fun listViewShowsPartnerCourses() {
        Repository.savePartnerCode(partnerCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        // 切到列表视图
        rule.onNodeWithContentDescription("切换课表/列表视图").performClick()
        rule.waitForIdle()
        assertTrue("列表里应显示自己的课", hasText("数据挖掘"))
        assertTrue("列表里应显示 TA 的课", hasText("❤️ 线性代数"))
        assertTrue("列表里应有 TA 的分组标题", hasText("❤️ 小美 的课"))
    }

    @Test
    fun listViewMarksNonThisWeekPartnerCourses() {
        // TA 有两门课：一门全学期（本周上），一门只在第 12 周（本周不上）
        val mixedCode = CoupleCode.encode(
            "小美",
            Schedule(
                term = "2026-2027-1", termStartMonday = "2026-08-31", campus = "xz",
                courses = listOf(
                    Course(
                        id = "a", name = "本周的课", teacher = "", location = "",
                        day = 2, startPeriod = 3, endPeriod = 4, weeks = (1..16).toList()
                    ),
                    Course(
                        id = "b", name = "第十二周的课", teacher = "", location = "",
                        day = 4, startPeriod = 1, endPeriod = 2, weeks = listOf(12)
                    )
                )
            )
        )
        Repository.savePartnerCode(mixedCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("切换课表/列表视图").performClick()
        rule.waitForIdle()

        // 列表是全学期总览：两门都在，但非本周的会标出实际周次
        assertTrue("本周的课在列表里", hasText("❤️ 本周的课"))
        // LazyColumn 只组合可见项，周四那门在屏外，先滚到它再断言
        // （本类的 hasText(String) 辅助函数遮蔽了 Compose 的同名 matcher，这里写全限定名）
        rule.onNode(hasScrollAction()).performScrollToNode(
            androidx.compose.ui.test.hasText("❤️ 第十二周的课")
        )
        rule.waitForIdle()
        assertTrue("非本周的课也在列表里（总览不隐藏）", hasText("❤️ 第十二周的课"))
        assertTrue("非本周应标注周次", hasText("非本周 · 12周"))
        // 本周的那门不该被标"非本周"
        assertFalse("本周的课不该被标非本周", hasText("非本周 · 1-16周"))
    }

    @Test
    fun bindingRecordsImportTimeAndUnbindClearsIt() {
        assertEquals("未绑定时没有时间戳", 0L, Repository.coupleBoundAt)
        Repository.savePartnerCode(partnerCode)
        assertTrue("绑定后应记录时间", Repository.coupleBoundAt > 0L)
        Repository.clearPartner()
        assertEquals("解除后时间戳一并清掉", 0L, Repository.coupleBoundAt)
    }

    @Test
    fun boundDialogShowsImportTime() {
        Repository.savePartnerCode(partnerCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onAllNodesWithText("管理")[0].performClick()
        rule.waitForIdle()
        // 刚绑定的应显示"今天导入"，提醒用户这份课表是什么时候拿到的
        // （副标题是拼接的整串，用子串匹配）
        assertTrue(
            "已绑定行应显示导入时间",
            rule.onAllNodesWithText("今天导入", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun tutorialMentionsCoupleSchedule() {
        Repository.showTutorial = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 教程内容随 v2.9.1 更新：补了情侣课表。
        // 教程内容区限高 420dp，靠后的条目会被裁掉不参与语义，这里只断言首屏能看到的。
        assertTrue("教程应已弹出", hasText("使用教程"))
        assertTrue("教程应介绍情侣课表", hasText("💞 情侣课表"))
        // 过时的"4 套色系"不该再出现（现在是 6 套）
        assertFalse("教程不该再说 4 套色系", hasText("4 套色系 + 自定义色相"))
    }

    @Test
    fun overlayFollowsWeekSwitch() {
        // TA 的课只在第 9 周；当前第 7 周不该出现，翻到第 9 周才出现
        val week9Code = CoupleCode.encode(
            "小美",
            Schedule(
                term = "2026-2027-1", termStartMonday = "2026-08-31", campus = "xz",
                courses = listOf(
                    Course(
                        id = "w9", name = "仅第九周", teacher = "李老师",
                        location = "教五-202", day = 2, startPeriod = 3, endPeriod = 4,
                        weeks = listOf(9)
                    )
                )
            )
        )
        Repository.savePartnerCode(week9Code)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        assertFalse("第 7 周不该显示第 9 周的课", hasText("❤️ 仅第九周"))
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertTrue("翻到第 9 周应显示", hasText("❤️ 仅第九周"))
    }

    @Test
    fun partnerTermStartMisalignmentHidesOtherTermCourses() {
        // TA 下学期才开学（起始日远晚于我）：我的这一周不在 TA 学期内 → 不显示
        val futureCode = CoupleCode.encode(
            "小美",
            Schedule(
                term = "2027-2028-1", termStartMonday = "2027-08-30", campus = "xz",
                courses = listOf(
                    Course(
                        id = "f", name = "未来课", teacher = "", location = "",
                        day = 2, startPeriod = 1, endPeriod = 2, weeks = (1..16).toList()
                    )
                )
            )
        )
        Repository.savePartnerCode(futureCode)
        Repository.coupleView = true
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertFalse("不在 TA 学期范围内的周次不显示其课程", hasText("❤️ 未来课"))
    }
}
