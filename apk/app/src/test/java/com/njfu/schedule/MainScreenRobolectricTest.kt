package com.njfu.schedule

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric + Compose：在 JVM 上跑界面（不需要模拟器 / KVM）。
 *
 * 目的：挡住"一滑就闪退"这类回归——拖动日期条、翻周、打开详情都不能崩，
 * 且滑完之后课表仍然正常显示。
 * 注意：只验证"能不能跑通 / 崩不崩"，像素级样式（好不好看、卡不卡）测不了。
 * 又：课表 pager 会同时组合相邻 3 页（beyondViewportPageCount=1），
 * 同一门课跨周出现时会有多个同名节点，所以断言用"至少存在一个"。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenRobolectricTest {

    @get:Rule
    val rule = createComposeRule()

    private fun seed() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.checkUpdate = false   // 测试里别发网络请求
        Repository.showTutorial = false  // 别弹教程盖住界面
        Repository.weekOverride = 7      // 固定"当前周"，行为可复现
        Repository.autoUpdate = false
        Repository.saveSchedule(
            Schedule(
                term = "2026-2027-1",
                termStartMonday = "2026-08-31",
                campus = "xz",
                courses = listOf(
                    Course(
                        id = "c1", name = "电气控制与PLC", teacher = "戴斌",
                        location = "教五楼-50320", day = 1, startPeriod = 1, endPeriod = 3,
                        weeks = (3..8).toList()
                    ),
                    Course(
                        id = "c2", name = "信号与系统分析", teacher = "焦万果",
                        location = "50308", day = 3, startPeriod = 3, endPeriod = 4,
                        weeks = (1..16).toList()
                    ),
                    Course(
                        id = "c3", name = "专业实习", teacher = "蒋小川", location = "",
                        day = 0, startPeriod = 1, endPeriod = 11, weeks = (7..9).toList()
                    )
                )
            )
        )
    }

    private fun hasText(text: String): Boolean =
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun composesMainScreenWithoutCrash() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertTrue("应显示课程名", hasText("电气控制与PLC"))
    }

    @Test
    fun swipingDateStripAndPagerDoesNotCrash() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        // 拖动日期条（v1.3.3 就是在这里一滑就闪退）
        repeat(3) {
            rule.onNodeWithTag("dateStrip").performTouchInput { swipeLeft() }
            rule.waitForIdle()
        }
        repeat(3) {
            rule.onNodeWithTag("dateStrip").performTouchInput { swipeRight() }
            rule.waitForIdle()
        }

        // 翻周（左右滑课表）
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithTag("weekPager").performTouchInput { swipeRight() }
        rule.waitForIdle()

        // 滑完之后界面还在、课表还能正常显示
        assertTrue("滑动后应仍显示课程名", hasText("电气控制与PLC"))
    }

    @Test
    fun refreshKeepsViewedWeekAndArrangement() {
        seed()   // weekOverride=7；专业实习在第 7-9 周
        val refresh = mutableStateOf(0)
        rule.setContent { ScheduleApp(refresh) }
        rule.waitForIdle()
        // 滑到下一周（离开"本周"）→ 出现"回到第 7 周"提示
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertTrue("滑动后应离开本周", hasText("回到第 7 周（本周）"))
        // 模拟后台自动更新完成：刷新不该把翻周位置弹回本周。
        // 回归：以前 key(refreshState) 会整树重建，翻周位置/实习会被重置（用户报的"划着划着实习就没了"）。
        refresh.value++
        rule.waitForIdle()
        assertTrue("刷新后不该弹回本周", hasText("回到第 7 周（本周）"))
    }

    @Test
    fun locationShownOnGridCardWhenPresent() {
        // 需求：有教室的课，课程格上要显示教室（没教室的课才不显示）。
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertTrue("有教室的课，楼名和房号应分行显示", hasText("教五楼") && hasText("50320"))
    }

    @Test
    fun switchingToBaimaKeepsRoomShortInGridAndDetails() {
        seed()
        val schedule = Repository.loadSchedule()
        val rawLocation = "白马校区四号楼白马校区4512"
        val course = schedule.courses.first().copy(location = rawLocation)
        Repository.saveSchedule(schedule.copy(courses = listOf(course)))
        rule.setContent { ScheduleApp(mutableStateOf(0)) }

        rule.onNodeWithContentDescription("切换校区").performClick()
        rule.onNodeWithText("白马").performClick()
        assertEquals("bm", Repository.loadSchedule().campus)
        assertTrue(hasText("08:30"))
        val building = rule.onAllNodesWithText("四号楼").fetchSemanticsNodes().first { it.boundsInRoot.height > 0f }
        val room = rule.onAllNodesWithText("4512").fetchSemanticsNodes().first { it.boundsInRoot.height > 0f }
        assertTrue("房号应显示在楼名下一行", room.boundsInRoot.top >= building.boundsInRoot.bottom)
        assertEquals(building.boundsInRoot.left, room.boundsInRoot.left, 0.5f)

        openDetail(course.name)
        assertTrue(hasText("教室"))
        assertTrue(hasText("四号楼4512"))
        assertFalse(hasText(rawLocation))
        assertEquals(rawLocation, Repository.loadSchedule().courses.single().location)
    }

    @Test
    fun teacherShownOnGridCard() {
        // 需求：所有课在课程格上都要显示老师（不用点进详情）。
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertTrue("课程格应显示老师", hasText("戴斌"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-mdpi")
    fun teacherVisibleEvenWithLongCourseName() {
        // 窄屏单节课放不下完整课名和教室时，教师仍要可见。
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.checkUpdate = false
        Repository.showTutorial = false
        Repository.weekOverride = 7
        Repository.autoUpdate = false
        Repository.saveSchedule(
            Schedule(
                term = "2026-2027-1", termStartMonday = "2026-08-31", campus = "xz",
                courses = listOf(
                    Course("c1", "面向复杂工程场景的人工智能系统设计与实践", "王老师",
                        "实验教学中心第三教学楼 50320", 1, 1, 1, (3..8).toList())
                )
            )
        )
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        val nodes = rule.onAllNodesWithText("王老师", substring = true).fetchSemanticsNodes()
            .filter { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
        assertTrue("长课名下老师仍应可见", nodes.isNotEmpty())
        val room = rule.onAllNodesWithText("50320").fetchSemanticsNodes()
        assertTrue("窄屏单节课仍应显示房号", room.any { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f })
    }

    @Test
    fun sundayWeekStartComposesAndSwipes() {
        seed()
        Repository.weekStartSunday = true   // 一周起点改周日（曾出现日期与课程对不齐）
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        assertTrue("周日起点应显示课程名", hasText("电气控制与PLC"))
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertTrue("周日起点翻周后仍应显示课程名", hasText("信号与系统分析"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun bottomArrangementRowSitsBelowGrid() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 课表 pager 同时组合相邻 3 页 → gridBody / bottomRow 各有 3 个；
        // 未显示的相邻页 bounds 是全 0（宽高为 0），必须过滤掉，否则会误取到它、
        // 断言 `0 >= -2` 恒真而"假通过"。只保留有实际尺寸的节点，再取最靠左的那个。
        // 用高屏（h1600dp）：11 节网格就有 638dp，矮屏上"安排"行在视口外会被裁成 0 尺寸。
        fun visible(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes()
            .filter { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
            .minByOrNull { it.boundsInRoot.left }
        val g = visible("gridBody")
        val r = visible("bottomRow")
        assertTrue("应有可见的课表网格", g != null)
        assertTrue("应有可见的底部'安排'行（含整周实习）", r != null)
        // "安排"行必须整体落在 11 节网格的下方。
        // 曾经它是 Box 的第二个子项，Box 默认把子项堆在左上 → 被压到课表顶部（用户报的 bug）。
        assertTrue(
            "安排行 top=${r!!.boundsInRoot.top} 应 >= 网格 bottom=${g!!.boundsInRoot.bottom}",
            r.boundsInRoot.top >= g.boundsInRoot.bottom - 2f
        )
    }

    @Test
    fun bottomRowHiddenInWeeksWithoutArrangement() {
        seed()
        // 整周实习是第 7-9 周。把"当前周"设到第 11 周：pager 只组合相邻 3 页（第 10/11/12 周），
        // 都不含第 7-9 周 → 整行、整张卡都不该出现（选 10 周不行：相邻的第 9 周仍在 7-9 内，
        // 离屏页会残留一个"专业实习"节点，导致 hasText 误判）。
        Repository.weekOverride = 11
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        val rows = rule.onAllNodesWithTag("bottomRow").fetchSemanticsNodes()
            .filter { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
        assertTrue("第11周无整周安排，不该显示'安排'行", rows.isEmpty())
        assertTrue("也不该显示'专业实习'卡片", !hasText("专业实习"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun bottomCardsSpanMondayToFriday() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        fun visible(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes()
            .filter { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
            .minByOrNull { it.boundsInRoot.left }
        val pager = visible("weekPager")!!
        val cards = visible("bottomCards")!!
        val col = pager.boundsInRoot.width / 7f
        // 卡片区应横跨【周一~周五】5 列（起点与课表第 1 列对齐，宽度≈5/7 的课表宽）
        assertTrue(
            "卡片区左缘应贴着课表第1列（周一）: cards.left=${cards.boundsInRoot.left} pager.left=${pager.boundsInRoot.left}",
            kotlin.math.abs(cards.boundsInRoot.left - pager.boundsInRoot.left) <= 2f
        )
        assertTrue(
            "卡片区宽度应≈5列: cards.w=${cards.boundsInRoot.width} 5列=${col * 5}",
            kotlin.math.abs(cards.boundsInRoot.width - col * 5) <= 4f
        )
    }

    @Test
    fun blankCellSelectsOnTapAndAddsOnDoubleTap() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 周六是空白格（testTag = b:6:1），避开启用了"整周实习"覆盖的周一到周五。
        // 课表 pager 会同时组合相邻 3 页，同名 testTag 有 3 个；取中间那一页（当前可见的）那个。
        val blanks = rule.onAllNodesWithTag("b:6:1")
        assertTrue("应能找到空白格", blanks.fetchSemanticsNodes().isNotEmpty())
        val blank = blanks[minOf(1, blanks.fetchSemanticsNodes().size - 1)]
        // 单击：只选中，不该弹出"添加课程"对话框
        blank.performTouchInput { click() }
        rule.waitForIdle()
        assertTrue("单击空白格不该弹添加框",
            rule.onAllNodesWithText("课程名（必填）").fetchSemanticsNodes().isEmpty())
        // 双击：弹出"添加课程"对话框
        blank.performTouchInput { doubleClick() }
        rule.waitForIdle()
        assertTrue("双击空白格应弹出添加框",
            rule.onAllNodesWithText("课程名（必填）").fetchSemanticsNodes().isNotEmpty())
    }

    /** 打开设置：点顶栏设置按钮，断言新设置界面渲染出来（分组标题 + 关键控件） */
    private fun openSettings() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        rule.onNodeWithTag("settingsButton").performClick()
        rule.waitForIdle()
    }

    private fun scrollSettingsTo(text: String): SemanticsNodeInteraction {
        rule.onNodeWithTag("settingsList").performScrollToNode(androidx.compose.ui.test.hasText(text))
        return rule.onNodeWithText(text)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun downloadWebsiteOpensTheCompleteAddress() {
        openSettings()
        scrollSettingsTo("下载网站").performClick()
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val intent = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertEquals("http://79.183.183.73:18582/njfu-tgNH1hpbO627RPomSwLQ0nCO/", intent.dataString)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun settingsDialogShowsAllSections() {
        // 设置界面美化后仍要能看到全部分组（回归：重构行式卡片别把某组漏掉）。
        openSettings()
        assertTrue("应有'设置'标题", hasText("设置"))
        for (section in listOf("色系", "外观", "一周起点", "账号与导入", "情侣课表", "背景图片", "更新", "学期", "导出", "关于")) {
            scrollSettingsTo(section).assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun settingsShowsKeyControlsAndPalettes() {
        openSettings()
        rule.onNodeWithTag("themeHueWheel").assertIsDisplayed()
        rule.onNodeWithTag("themeMenu").performClick()
        for (theme in listOf("马卡龙", "海盐", "樱花", "抹茶")) {
            rule.onNodeWithTag("themeChoice:${PALETTE_NAMES.indexOf(theme)}").assertTextEquals(theme)
        }
        rule.onNodeWithTag("themeChoice:0").performClick()
        for (control in listOf("主题模式", "每周从哪天开始", "学号 / 账号",
            "打开时自动更新", "课表归档", "下载网站", "第一周周一")) {
            scrollSettingsTo(control).assertIsDisplayed()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-mdpi")
    fun narrowScreenCanPreviewCancelAndSaveStarryTheme() {
        checkThemeSelection("星空")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-mdpi")
    fun narrowScreenCanPreviewCancelAndSaveDeerTheme() {
        checkThemeSelection("鹿鸣")
    }

    private fun checkThemeSelection(name: String) {
        seed()
        Repository.paletteId = 0
        Repository.customHue = 175
        Repository.themeMode = "light"
        val refresh = mutableStateOf(0)
        rule.setContent { ScheduleApp(refresh) }
        fun previewTheme() {
            rule.onNodeWithTag("settingsButton").performClick()
            rule.onNodeWithText("色系").assertIsDisplayed()
            rule.onNodeWithTag("themeMenu").performClick()
            rule.onNodeWithTag("themeChoice:${PALETTE_NAMES.indexOf(name)}").performScrollTo()
                .assertIsDisplayed().performClick()
            rule.onNodeWithTag("themeMenu").assertTextEquals(name)
            scrollSettingsTo("深色").assertIsDisplayed().performClick()
            rule.onNodeWithText("深色").assertIsSelected()
        }
        previewTheme()
        rule.onNodeWithText("取消").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("色系").assertDoesNotExist()
        assertEquals(0, Repository.paletteId)
        assertEquals(175, Repository.customHue)
        assertEquals("light", Repository.themeMode)

        previewTheme()
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        assertEquals(PALETTE_NAMES.indexOf(name), Repository.paletteId)
        assertEquals(-1, Repository.customHue)
        val colors = currentAppColors(ApplicationProvider.getApplicationContext())
        assertTrue(colors.dark)
        assertEquals(name == "星空", colors.starry)
        assertEquals(name == "鹿鸣", colors.deer)
        rule.onNodeWithTag("settingsButton").performClick()
        rule.onNodeWithTag("themeMenu").assertTextEquals(name)
        rule.onNodeWithTag("themeHueWheel").performTouchInput {
            click(center + Offset(width * 0.4f, 0f))
        }
        rule.onNodeWithTag("themeMenu").assertTextEquals("自定义")
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        assertEquals(0, Repository.customHue)
        val custom = currentAppColors(ApplicationProvider.getApplicationContext())
        assertFalse(custom.starry || custom.deer)
    }

    @Test
    fun swipingHeaderNavigatesTheGridAndSwitchingViewsKeepsTheWeek() {
        seed()
        val refresh = mutableStateOf(0)
        rule.setContent { ScheduleApp(refresh) }
        rule.onNodeWithTag("dateStrip").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithText("第 8 周", substring = true).assertIsDisplayed()
        rule.onNodeWithText("10/19").assertIsDisplayed()
        repeat(2) {
            rule.onNodeWithContentDescription("切换课表/列表视图").performClick()
            rule.waitForIdle()
        }
        rule.onNodeWithText("10/19").assertIsDisplayed()
        Repository.weekOverride = 11
        refresh.value++
        rule.waitForIdle()
        rule.onNodeWithText("11/9").assertIsDisplayed()
        assertFalse(hasText("回到第 11 周（本周）"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h540dp-mdpi")
    fun bottomArrangementCanBeScrolledIntoViewWhenAdjacentWeeksAreShorter() {
        seed()
        val schedule = Repository.loadSchedule()
        Repository.saveSchedule(schedule.copy(courses = schedule.courses.map {
            if (it.day == 0) it.copy(weeks = listOf(7)) else it
        }))
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.onNodeWithTag("weekScroll").performTouchInput { swipeUp() }
        rule.waitForIdle()
        rule.onNodeWithText("专业实习").assertIsDisplayed().performClick()
        rule.onNodeWithTag("detailDeleteButton").assertIsDisplayed()
    }

    @Test
    fun allOtherWeekCoursesInOneGapAreVisible() {
        seed()
        Repository.showOtherWeekCourses = true
        val schedule = Repository.loadSchedule()
        Repository.saveSchedule(schedule.copy(courses = listOf(
            Course("x", "周五实验", "陈", "", 5, 3, 4, listOf(1)),
            Course("y", "周五数学", "王", "", 5, 1, 2, listOf(2))
        )))
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        assertEquals(1, visibleTextCount("周五实验"))
        assertEquals(1, visibleTextCount("周五数学"))
    }

    /** 当前可见的课程格文本节点数（相邻 3 页离屏页 bounds 为 0 但文本仍在，必须过滤） */
    private fun visibleTextCount(name: String): Int =
        rule.onAllNodesWithText(name).fetchSemanticsNodes()
            .count { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }

    /** 切换一周起点（周一/周日）后，课表列序必须跟着换。
     *  回归：列内容被 remember(week, inWeek, otherWeek) 缓存但键里没有"星期几"，
     *  起点切换后每列位置对应的星期变了、缓存没失效 → 只有日期条换列、课表不动。 */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun weekStartSundayReordersGridColumns() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.checkUpdate = false
        Repository.showTutorial = false
        Repository.weekOverride = 7
        Repository.autoUpdate = false
        Repository.weekStartSunday = false
        Repository.saveSchedule(
            Schedule(
                "2026-2027-1", "2026-08-31", "xz",
                listOf(
                    Course("d1", "周一课", "师A", "101", 1, 1, 2, (1..16).toList()),
                    Course("d7", "周日课", "师B", "201", 7, 1, 2, (1..16).toList())
                )
            )
        )
        val refresh = mutableStateOf(0)
        rule.setContent { ScheduleApp(refresh) }
        rule.waitForIdle()

        fun leftOf(name: String): Float? =
            rule.onAllNodesWithText(name).fetchSemanticsNodes()
                .filter { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f }
                .minByOrNull { it.boundsInRoot.left }?.boundsInRoot?.left

        // 周一起点：周一在第 1 列、周日在第 7 列
        assertTrue(leftOf("周一课")!! < leftOf("周日课")!!)
        // 切到周日起点（设置保存会 refreshState++）
        Repository.weekStartSunday = true
        refresh.value++
        rule.waitForIdle()
        assertTrue(
            "切周日起点后课表列序要跟着换（周日应跑到第 1 列），" +
                "周一left=${leftOf("周一课")} 周日left=${leftOf("周日课")}",
            leftOf("周日课")!! < leftOf("周一课")!!
        )
    }

    /** 打开一门课的详情弹窗：单击选中 + 再单击（网格手势是 pointerInput，注入真实触摸才触发）。
     *  半透明的"非本周课"单击就直接开详情，所以单击后先看弹窗出没出现，没出再补一次双击。 */
    private fun openDetail(name: String) {
        val nodes = rule.onAllNodesWithText(name).fetchSemanticsNodes()
        val visible = nodes.withIndex().filter { it.value.boundsInRoot.width > 0f && it.value.boundsInRoot.height > 0f }
        assertTrue("应能找到可见的课程格：$name", visible.isNotEmpty())
        val i = visible.first().index
        rule.onAllNodesWithText(name)[i].performClick()
        rule.waitForIdle()
        if (rule.onAllNodesWithText("备忘录", substring = true).fetchSemanticsNodes().isEmpty()) {
            // 第二次用 doubleClick（与 blankCell 用例同款）：两次独立单击会被双击检测窗口吞掉
            rule.onAllNodesWithText(name)[i].performTouchInput { doubleClick() }
            rule.waitForIdle()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun deleteCourseFlowWholeSemesterRemovesFromGrid() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        openDetail("信号与系统分析")
        assertTrue("应打开详情弹窗", hasText("教室"))
        // 详情底部「删除」→ 确认框（默认整学期）→ 确认删除
        rule.onNodeWithTag("detailDeleteButton").performClick()
        rule.waitForIdle()
        assertTrue("应弹出删除确认框", hasText("删除范围"))
        rule.onNodeWithTag("confirmDeleteButton").performClick()
        rule.waitForIdle()
        assertEquals(
            "删除后网格里不该再有这门课", 0, visibleTextCount("信号与系统分析")
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun deleteCourseThisWeekOnlyKeepsOtherWeeks() {
        seed()  // 信号与系统分析 1-16 周；当前周固定第 7 周
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        openDetail("信号与系统分析")
        rule.onNodeWithTag("detailDeleteButton").performClick()
        rule.waitForIdle()
        // 切到「仅第 7 周」再确认
        rule.onAllNodesWithText("仅第 7 周")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("confirmDeleteButton").performClick()
        rule.waitForIdle()
        // 第 7 周不再显示（相邻周页面上还有，但离屏不可见）；数据里其余周次保留
        assertEquals(
            "第 7 周不该再显示这门课", 0, visibleTextCount("信号与系统分析")
        )
        val c = Repository.loadSchedule().courses.first { it.id == "c2" }
        assertEquals("其余周次要保留", "1-6,8-16", formatWeeks(c.weeks))
        assertTrue("拆剩的课要标 edited（防重抓覆盖回完整周次）", c.edited)
    }

    /** 详情弹窗规格：节次/教室/老师/周次/学分固定显示；没数据的显 "——" 占位、学分可自己填 */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun detailDialogAlwaysShowsAllFieldRows() {
        seed()   // 种子里没有学分数据 → 学分行以前会整行消失
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 专业实习：教室为空 → 详情里要显示 "——" 占位而不是空着/整行消失
        openDetail("专业实习")
        assertTrue("教室行要显示", hasText("教室"))
        assertTrue("老师行要显示", hasText("老师"))
        assertTrue("周次行要显示", hasText("周次"))
        assertTrue("学分行要显示（只读，与其它行统一）", hasText("学分"))
        assertTrue("空值要显占位符 ——", hasText("——"))
    }

    /** 详情页备忘录可编辑保存；学分只读（风格统一），在编辑弹窗里改并写回表格数据 */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun detailNoteSavesAndCreditEditsInEditDialog() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 备忘录：详情页保存
        openDetail("信号与系统分析")
        rule.onNodeWithTag("detailNoteField").performTextInput("第10周交报告")
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        var c = Repository.loadSchedule().courses.first { it.id == "c2" }
        assertEquals("备忘录要写回课表数据", "第10周交报告", c.note)
        assertTrue("学分行此时应为空", c.credit.isNullOrEmpty())
        // 学分：进编辑弹窗填写保存
        rule.onAllNodesWithText("编辑")[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("editCreditField").performTextInput("3.5")
        rule.onNodeWithTag("editSaveButton").performClick()
        rule.waitForIdle()
        c = Repository.loadSchedule().courses.first { it.id == "c2" }
        assertEquals("学分要写回课表数据", "3.5", c.credit)
        assertEquals("备忘录不能被编辑弹窗弄丢", "第10周交报告", c.note)
    }

    /** 清空时段 = 整门课删除（用户明确要求的第二条删除路径） */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun editDialogClearingAllSlotsDeletesCourse() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        openDetail("信号与系统分析")
        rule.onAllNodesWithText("编辑")[0].performClick()
        rule.waitForIdle()
        // 时段网格：格子是 pointerInput 画的（无独立语义节点），注入真实触摸坐标点选。
        // 课程在周三第 3、4 节（格子 32dp×20dp），逐个取消选择 → 清空
        fun toggle(d: Int, p: Int) = rule.onNodeWithTag("periodGrid").performTouchInput {
            click(Offset(left + (d - 0.5f) * 32.dp.toPx(), top + (p - 0.5f) * 20.dp.toPx()))
        }
        toggle(3, 3)
        rule.waitForIdle()
        toggle(3, 4)
        rule.waitForIdle()
        rule.onNodeWithTag("editSaveButton").performClick()
        rule.waitForIdle()
        assertFalse(
            "时段清空后整门课要被删除",
            Repository.loadSchedule().courses.any { it.id == "c2" }
        )
    }

    /** 编辑弹窗取消"同步修改"后，时段必须还原成这一节自己的（带着并集保存会炸出重复课） */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun editDialogUncheckSyncDoesNotDuplicateCourses() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.checkUpdate = false
        Repository.showTutorial = false
        Repository.weekOverride = 7
        Repository.autoUpdate = false
        Repository.saveSchedule(
            Schedule(
                "2026-2027-1", "2026-08-31", "xz",
                listOf(
                    Course("m1", "高等数学", "张三", "50320", 1, 1, 2, (1..16).toList()),
                    Course("m2", "高等数学", "张三", "50320", 3, 3, 4, (1..16).toList())
                )
            )
        )
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        openDetail("高等数学")   // 打开的是周一那节
        rule.onAllNodesWithText("编辑")[0].performClick()
        rule.waitForIdle()
        // 取消"同步修改本周所有同名课"
        rule.onNodeWithTag("editSyncRow").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("editSaveButton").performClick()
        rule.waitForIdle()
        val courses = Repository.loadSchedule().courses
        assertEquals("取消同步后保存不能炸出重复课", 2, courses.size)
        assertEquals("周一那节保持原时段", 1, courses.first { it.day == 1 }.startPeriod)
        assertEquals("周三那节不受影响", 1, courses.count { it.day == 3 })
    }

    /** 不在本周的课（半透明"非本周课程"）删除时：不提供无效的"仅本周"，只能整学期删 */
    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun deleteDialogHidesThisWeekOptionForCourseNotInCurrentWeek() {
        seed()
        Repository.showOtherWeekCourses = true
        // 电气控制与PLC 是 3-8 周，第 7 周在课；改用"仅第 10-12 周"的课来当半透明课不好种，
        // 直接把 weekOverride 设到 11（实习 7-9 周不在；信号 1-16 在）——用一个 10-12 周的课
        Repository.saveSchedule(
            Schedule(
                "2026-2027-1", "2026-08-31", "xz",
                listOf(
                    Course("c2", "信号与系统分析", "焦万果", "50308", 3, 3, 4, (1..16).toList()),
                    Course("c9", "生产实习", "赵六", "厂房", 2, 1, 2, listOf(10, 11, 12))
                )
            )
        )
        Repository.weekOverride = 7
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()
        // 生产实习不在第 7 周 → 半透明显示，点开详情 → 删除
        openDetail("生产实习")
        rule.onNodeWithTag("detailDeleteButton").performClick()
        rule.waitForIdle()
        assertTrue(
            "不在本周的课不该出现'仅第 7 周'选项",
            rule.onAllNodesWithText("仅第 7 周").fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            "应提示只能整学期删除",
            rule.onAllNodesWithText("只能整学期删除", substring = true).fetchSemanticsNodes().isNotEmpty()
        )
        // 整学期删除仍然有效
        rule.onNodeWithTag("confirmDeleteButton").performClick()
        rule.waitForIdle()
        assertEquals(
            "整学期删除要生效", 0, visibleTextCount("生产实习")
        )
        assertFalse(Repository.loadSchedule().courses.any { it.id == "c9" })
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun doubleTapInLongBlankUsesTappedPeriod() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        val blanks = rule.onAllNodesWithTag("b:6:1")
        val index = blanks.fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.width > 0f }
        blanks[index].performTouchInput { doubleClick(Offset(center.x, 58.dp.toPx() * 8.5f)) }
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("游泳")
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        val added = Repository.loadSchedule().courses.single { it.name == "游泳" }
        assertEquals(6, added.day)
        assertEquals(9, added.startPeriod)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun swipeThenDeleteUsesViewedWeek() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        openDetail("信号与系统分析")
        rule.onNodeWithTag("detailDeleteButton").performClick()
        rule.onNodeWithText("仅第 8 周").performClick()
        rule.onNodeWithTag("confirmDeleteButton").performClick()
        rule.waitForIdle()
        val remaining = Repository.loadSchedule().courses.single { it.id == "c2" }
        assertEquals("1-7,9-16", formatWeeks(remaining.weeks))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun swipeThenEditArrangementKeepsOtherWeeks() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        openDetail("专业实习")
        rule.onNodeWithText("编辑").performClick()
        rule.onNodeWithText("仅第 8 周").performClick()
        rule.onNodeWithTag("editCreditField").performTextInput("2")
        rule.onNodeWithTag("editSaveButton").performClick()
        rule.waitForIdle()
        val courses = Repository.loadSchedule().courses.filter { it.day == 0 }
        assertEquals("2", courses.single { it.weeks == listOf(8) }.credit)
        assertTrue(courses.single { it.weeks == listOf(7, 9) }.credit.isNullOrEmpty())
    }

    @Test
    fun finalPageShowsAllSevenDatesAfterSwipe() {
        seed()
        Repository.weekOverride = 52
        Repository.weekStartSunday = false
        val refresh = mutableStateOf(0)
        rule.setContent { ScheduleApp(refresh) }
        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        for (date in listOf("8/30", "8/31", "9/1", "9/2", "9/3", "9/4", "9/5")) {
            rule.onNodeWithText(date).assertIsDisplayed()
        }
        Repository.weekStartSunday = true
        refresh.value++
        rule.waitForIdle()
        rule.onNodeWithText("8/29").assertIsDisplayed()
        rule.onNodeWithText("9/4").assertIsDisplayed()
        assertEquals(0, visibleTextCount("9/5"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun emptyScheduleCanSaveFirstCourseWithoutImport() {
        seed()
        Repository.saveSchedule(Schedule())
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.onNodeWithText("手动添加课程").performClick()
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("大学英语")
        rule.onNodeWithText("仅第 7 周").performClick()
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        val added = Repository.loadSchedule().courses.single()
        assertEquals("大学英语", added.name)
        assertEquals(listOf(7), added.weeks)
        assertEquals(1, visibleTextCount("大学英语"))
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h1600dp-mdpi")
    fun listOffersDetailsForWholeWeekArrangements() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.onNodeWithContentDescription("切换课表/列表视图").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("整周安排").assertIsDisplayed()
        rule.onNodeWithText("专业实习").performClick()
        rule.onNodeWithTag("detailDeleteButton").assertExists()
    }
}
