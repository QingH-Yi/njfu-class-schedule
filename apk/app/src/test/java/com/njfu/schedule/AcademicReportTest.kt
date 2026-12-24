package com.njfu.schedule

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class AcademicReportTest {
    @Test fun partialExamOrDifferentTermDoesNotReplaceCurrentCounts() {
        val report = readAcademicReport("""{"date":"2026-12-23","items":[{"课程名称":"合成课"}],"missingBatches":1,"exams":"—"}""",true)!!
        assertEquals(1,report.missingBatches)
        assertEquals("4",readAcademicOverview(report.mergeOverview("""{"exams":"4"}""","exams"))["exams"])
        val req = AcademicRequest("a","selection",0,LocalDate.of(2026,12,23))
        assertTrue(academicTerms(req.date).contains("2026-2027-2"))
        assertFalse(req.stillCurrent(req.copy(semester="2026-2027-2"),"a"))
    }
    @Test fun privacySafeDiagnosticsAndRegistrationLog() {
        assertEquals("S4-W",academicFormatCode("<html>private-fixture</html>","selection"))
        assertEquals("S4-I",academicFormatCode("""{"private-fixture":"private-fixture"}""","selection"))
        assertEquals("E4-R",academicFormatCode("""{"items":[{}]}""","exams"))
        assertEquals("E4-D",academicFormatCode("""{"items":[]}""","exams"))
        assertTrue(readAcademicReport("""{"items":[],"date":"2026-12-23","selectionLog":true}""",fresh=true)!!.selectionLog)
        assertFalse(readAcademicReport("""{"items":[]}""")!!.selectionLog)
    }
    @Test fun invalidResponseIsNotAnEmptySuccessfulResult() {
        listOf(null, "", "{broken", "{}", """{"items":{}}""", """{"items":[null]}""",
            """{"items":[{}]}""", """{"ok":false,"items":[]}""", """{"error":"failed","items":[]}""",
            """{"items":[{"课程名":"合成示例"},{}]}""").forEach { assertNull(readAcademicReport(it)) }
        val empty = readAcademicReport("""{"items":[],"date":"2026-12-23","emptyReason":"示例空结果"}""", fresh=true)!!
        assertEquals("示例空结果", empty.emptyReason)
        assertTrue(empty.rows.isEmpty())
    }

    @Test fun oldUndatedCacheCanRenderButCannotReplaceGoodData() {
        val old = """{"items":[{"科目":"示例","成绩":88,"学分":null,"备注":{}}],"gpa":null,"credits":[]}"""
        val report = readAcademicReport(old)!!
        assertNull(report.date)
        assertNull(report.gpa)
        assertNull(report.credits)
        assertEquals(mapOf("科目" to "示例", "成绩" to "88"), report.rows.single())
        assertNull(readAcademicReport(old, fresh=true))
        assertNull(readAcademicReport("""{"date":"broken","items":[]}""", fresh=true))
    }

    @Test fun searchMatchesNameOrSemesterOrScoreNotEmptyRows() {
        val data = readAcademicReport("""{"items":[{"课程名称":"模拟示例","学期":"Autumn","总评":95},{"课程名称":"离散示例","总评":84}]}""")!!
        assertEquals(2, data.matches("  ").size)
        for (query in listOf("模拟", " autumn ", "95"))
            assertEquals("模拟示例", data.matches(query).single()["课程名称"])
        assertTrue(data.matches("未匹配").isEmpty())
    }

    @Test fun summaryMergesOnlyFieldsForTheSelectedReport() {
        val old = """{"gpa":"3.1","credits":"18","date":"2026-12-22","exams":"3"}"""
        val report = readAcademicReport("""{"items":[],"date":"2026-12-23","exams":2,"gpa":3.5,"credits":22}""")!!
        val grades = readAcademicOverview(report.mergeOverview(old, "grades"))
        assertEquals(mapOf("gpa" to "3.5","credits" to "22","date" to "2026-12-22","exams" to "3"), grades)
        val exams = readAcademicOverview(report.mergeOverview(old,"exams"))
        assertEquals(mapOf("gpa" to "3.1","credits" to "18","date" to "2026-12-23","exams" to "2"), exams)
        assertEquals(emptyMap<String,String>(), readAcademicOverview("""{"gpa":null,"credits":{},"date":[],"exams":false}"""))
    }

    @Test fun lateReplyCannotWriteAfterAccountTabRevisionOrDayChanges() {
        val initial = AcademicRequest("sample-A","grades",1,LocalDate.of(2026,12,23))
        assertTrue(initial.stillCurrent(initial, "sample-A"))
        assertFalse(initial.stillCurrent(initial, "sample-B"))
        assertFalse(initial.stillCurrent(initial, null))
        listOf(null, initial.copy(user="sample-B"), initial.copy(kind="exams"),
            initial.copy(revision=2), initial.copy(date=initial.date.plusDays(1))).forEach {
            assertFalse(initial.stillCurrent(it, "sample-A"))
        }
    }
}
