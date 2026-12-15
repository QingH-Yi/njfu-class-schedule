package com.njfu.schedule

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w320dp-h1200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddEditCourseRobolectricTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun addingSeparatePeriodsKeepsGapsAndLastCellOnNarrowScreen() {
        var saved = emptyList<Course>()
        rule.setContent {
            AddCourseDialog(1, 1, 7, appColors(false, 0, -1), onDismiss = {}, onConfirm = { saved = it })
        }
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("测量学")
        // 初始周一第 1 节，再点周一第 5 节和最右下角的周日第 12 节。
        val grid = rule.onNodeWithTag("periodGrid")
        grid.performTouchInput { click(Offset(center.x / 7, center.y * 9 / 12)) }
        grid.performTouchInput { click(Offset(center.x * 13 / 7, center.y * 23 / 12)) }
        rule.onNodeWithText("保存").performClick()
        rule.waitForIdle()
        assertEquals(
            listOf(Triple(1, 1, 1), Triple(1, 5, 5), Triple(7, 12, 12)),
            saved.map { Triple(it.day, it.startPeriod, it.endPeriod) }
        )
    }

    @Test
    fun fastDragAcrossSeveralCellsFillsAndErasesTheRun() {
        val selected = mutableStateOf(emptySet<Pair<Int, Int>>())
        rule.setContent {
            PeriodPicker(selected.value, appColors(true, 0, -1)) { selected.value = it }
        }
        fun drag() = rule.onNodeWithTag("periodGrid").performTouchInput {
            down(Offset(center.x, center.y / 12))
            moveTo(Offset(center.x, center.y * 9 / 12))
            up()
        }
        drag()
        rule.waitForIdle()
        assertEquals((1..5).map { 4 to it }.toSet(), selected.value)
        drag()
        rule.waitForIdle()
        assertEquals(emptySet<Pair<Int, Int>>(), selected.value)
    }

    @Test
    fun invalidWeeksBlockSavingOnlyWhenEditingTheTerm() {
        val course = Course("c1", "测量学", "", "", 1, 1, 2, (1..9).toList())
        var savedWeeks: List<Int>? = null
        rule.setContent {
            EditCourseDialog(course, 7, appColors(false, 0, -1), onDismiss = {},
                onConfirm = { _, _, _, _, _, weeks, _, _ -> savedWeeks = weeks })
        }
        val field = rule.onNodeWithTag("editWeeksField")
        val save = rule.onNodeWithTag("editSaveButton")
        field.performTextReplacement("1-9,99")
        save.assertIsNotEnabled()
        rule.onNodeWithText("仅第 7 周").performClick()
        save.assertIsEnabled()
        rule.onNodeWithText("整个学期").performClick()
        save.assertIsNotEnabled()
        field.performTextReplacement("1-3,9")
        save.assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(listOf(1, 2, 3, 9), savedWeeks)
    }
}
