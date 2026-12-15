package com.njfu.schedule

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 情侣课表的界面回归：TA 的课能叠加进网格、点开只读详情、爱心按钮能开关。
 * 和 MainScreenRobolectricTest 一样只验证"跑得通 / 内容在不在"，不验证像素。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoupleScreenRobolectricTest {

    @get:Rule
    val rule = createComposeRule()

    private fun seed() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Repository.init(ctx)
        Repository.checkUpdate = false
        ReviewApi.enabledOverride = false   // 不真连投票服务器
        Repository.showTutorial = false
        Repository.weekOverride = 7
        Repository.autoUpdate = false
        Repository.coupleMyName = "小美"
        Repository.saveSchedule(
            Schedule(
                term = "2026-2027-1",
                termStartMonday = "2026-08-31",
                campus = "xz",
                courses = listOf(
                    Course(
                        id = "own1", name = "数据挖掘", teacher = "王老师",
                        location = "白马校区四号楼 白马校区4512", day = 1, startPeriod = 1, endPeriod = 2,
                        weeks = (1..16).toList()
                    )
                )
            )
        )
        val partnerSchedule = Schedule(
            term = "2026-2027-1",
            termStartMonday = "2026-08-31",
            campus = "xz",
            courses = listOf(
                Course(
                    id = "x", name = "线性代数", teacher = "李老师",
                    location = "白马校区四号楼白马校区50210", day = 2, startPeriod = 3, endPeriod = 4,
                    weeks = (1..16).toList()
                ),
                Course(
                    id = "y", name = "金工实习", teacher = "张老师",
                    location = "", day = 0, startPeriod = 1, endPeriod = 11,
                    weeks = (7..8).toList()
                ),
                Course(
                    id = "overlap", name = "自然地理", teacher = "赵老师",
                    location = "白马校区二号楼 白马校区2105", day = 1, startPeriod = 2, endPeriod = 3,
                    weeks = listOf(7)
                )
            )
        )
        Repository.savePartnerCode(CoupleCode.encode("小美", partnerSchedule))
        Repository.coupleView = true
    }

    private fun hasText(text: String): Boolean =
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** 点屏幕上真正可见的那个节点（pager 会组合相邻页，同名/同 tag 节点不止一个） */
    private fun clickVisible(tag: String) {
        val nodes = rule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val idx = nodes.indexOfFirst { it.boundsInRoot.width > 0 && root.overlaps(it.boundsInRoot) }
        require(idx >= 0) { "屏幕上找不到可见节点：$tag" }
        rule.onAllNodesWithTag(tag)[idx].performClick()
    }

    @Test
    fun partnerCoursesOverlayToggleAndReadOnlyDetail() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        rule.waitForIdle()

        // 自己的课和 TA 的课同时在网格里
        assertTrue("应显示自己的课", hasText("数据挖掘"))
        assertTrue("应显示 TA 的课", hasText("线性代数"))
        assertTrue("应有情侣课表图例", hasText("情侣课表 · 粉色是 小美 的课"))

        // 点 TA 的课 → 只读详情（pager 会同时组合相邻页，取屏幕上真正可见的那个节点）
        clickVisible("partner:p0")
        rule.waitForIdle()
        assertTrue("应打开 TA 的课程详情", hasText("小美 的课"))
        assertTrue(hasText("四号楼50210"))
        assertFalse(hasText("白马校区四号楼白马校区50210"))
        assertTrue(
            "详情应说明只读",
            hasText("这是 TA 的课表内容，只读；不会影响你自己的课表。")
        )
        rule.onAllNodesWithText("关闭")[0].performClick()
        rule.waitForIdle()

        // 爱心按钮关闭情侣视图：TA 的课和图例都消失
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()
        assertFalse("关闭后不再显示图例", hasText("情侣课表 · 粉色是 小美 的课"))
        assertFalse("关闭后不再显示 TA 的课", hasText("线性代数"))
        assertTrue("自己的课不受影响", hasText("数据挖掘"))

        // 再点一下恢复
        rule.onNodeWithTag("coupleButton").performClick()
        rule.waitForIdle()
        assertTrue("重新开启后 TA 的课回来", hasText("线性代数"))
    }

    @Test
    fun overlapShowsShortRoomsAndClearsAfterSwipingToADifferentWeek() {
        seed()
        rule.setContent { ScheduleApp(mutableStateOf(0)) }
        assertTrue(hasText("四号楼4512"))
        assertTrue(hasText("二号楼2105"))
        assertFalse(hasText("王老师"))
        assertFalse(hasText("赵老师"))
        assertTrue(visibleOverlap())

        rule.onNodeWithTag("weekPager").performTouchInput { swipeLeft() }
        assertFalse(visibleOverlap())
    }

    private fun visibleOverlap(): Boolean {
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        return rule.onAllNodesWithTag("paired:own1").fetchSemanticsNodes().any {
            it.boundsInRoot.width > 0 && root.overlaps(it.boundsInRoot)
        }
    }
}
