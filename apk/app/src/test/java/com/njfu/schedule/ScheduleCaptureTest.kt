package com.njfu.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleCaptureTest {
    @Test
    fun capturesEveryTeacherAcrossTheDisplayAndDetailLayers() {
        val html = table("""
            <div class="kbcontent1">
              <font>设计实验</font><font title="周次">3-7(单周)</font><font title="教师">甲老师</font>
            </div>
            <div class="kbcontent">
              <font>设计实验</font><font title="周次（节次）">3-7(单周)[11-12节]</font>
              <font title="任课教师">甲老师、乙老师</font>
              <font title="授课教师">丙老师</font>
              <font title="教学楼">实验楼</font><font title="教室">1032</font><font title="学分">2.5</font>
            </div>
        """.trimIndent())
        val capture = ScheduleCapture.verify(requireNotNull(JwxtParser.parseHtml(html)), emptyList())
        val row = capture.rows.single()
        assertEquals("甲老师,乙老师,丙老师", row.course.teacher)
        assertEquals("实验楼 1032", row.course.location)
        assertEquals("2.5", row.course.credit)
        assertEquals(listOf(3, 5, 7), row.course.weeks)
        assertEquals(11 to 12, row.course.startPeriod to row.course.endPeriod)
        assertTrue(row.missing.isEmpty())
        assertFalse(capture.needsReview)
    }

    @Test
    fun mirrorsTeachersFromPortalWhenSlotAndWeeksMatch() {
        val primary = table("""
            <div class="kbcontent"><font>设计实验</font>
              <font title="周次">5(周)[11-12节]</font><font title="教师">甲老师</font>
              <font title="教室">白马校区四号楼白马校区4512</font>
            </div>
        """.trimIndent())
        val popup = table("""
            <span class="box"><p>设计实验</p><p>教师：甲老师、乙老师</p>
              <span class="text">11-12小节 第5周</span></span>
            <div class="item-box"><p>设计实验</p><span>11-12小节</span><span>第5周</span>
              <span>教师：甲老师</span><span>四号楼 4512</span><span>学分：2.5</span></div>
        """.trimIndent())
        val capture = ScheduleCapture.verify(requireNotNull(JwxtParser.parseHtml(primary)), listOf(popup))
        assertEquals("甲老师,乙老师", capture.rows.single().course.teacher)
        assertEquals("2.5", capture.rows.single().course.credit)
        assertEquals("白马校区四号楼白马校区4512", capture.rows.single().course.location)

        val otherCampus = ScheduleCapture.verify(
            requireNotNull(JwxtParser.parseHtml(primary)),
            listOf(popup.replace("四号楼 4512", "淮安校区四号楼 4512"))
        )
        assertEquals("甲老师", otherCampus.rows.single().course.teacher)
    }

    @Test
    fun unionsPartialTeacherListsAcrossRoundsWhenTimeWeeksAndRoomAgree() {
        val base = Course("a", "设计实验", "甲老师", "白马校区四号楼白马校区4512", 1, 11, 12, listOf(5))
        val rounds = listOf(
            ParseResult("2026-2027-1", listOf(base)),
            ParseResult("2026-2027-1", listOf(base.copy(id = "b", teacher = "乙老师,丙老师", location = "四号楼 4512"))),
            ParseResult("2026-2027-1", listOf(base.copy(id = "c", teacher = "丙老师,丁老师"))),
        )
        val course = unionRoundResults(rounds).courses.single()
        assertEquals("甲老师,乙老师,丙老师,丁老师", course.teacher)
        assertEquals(base.location, course.location)
    }

    @Test
    fun flagsUnparsedMarkedCellsAndMissingFields() {
        val html = table("""
            <div class="kbcontent"><font>设计实验</font><font title="教师">甲老师</font></div>
        """.trimIndent(), extra = "<td><div class='kbcontent'><font title='教师'>乙老师</font></div></td>")
        val capture = ScheduleCapture.verify(requireNotNull(JwxtParser.parseHtml(html)), emptyList())
        assertEquals(1, capture.unmappedCells)
        assertEquals(listOf("学分", "教室", "周次"), capture.rows.single().missing)
        assertTrue(capture.needsReview)
    }

    @Test
    fun archiveRequiresAnExplicitHttpsEndpoint() {
        assertEquals("https://example.test/archive", ScheduleArchive.normalizeServerUrl(" https://example.test/archive/ "))
        assertNull(ScheduleArchive.normalizeServerUrl("http://79.183.183.73/"))
        assertNull(ScheduleArchive.normalizeServerUrl("https://test:password@example.test/archive"))
        assertNull(ScheduleArchive.normalizeServerUrl("https://example.test/archive?token=example"))
    }

    private fun table(content: String, extra: String = "<td></td>"): String = """
        <table>
          <tr><th>节次</th><th>星期一</th><th>星期二</th><th>星期三</th><th>星期四</th><th>星期五</th></tr>
          <tr><td>第六大节</td><td>$content</td>$extra<td></td><td></td><td></td></tr>
        </table>
    """.trimIndent()
}
