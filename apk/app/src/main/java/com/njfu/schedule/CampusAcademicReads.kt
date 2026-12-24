package com.njfu.schedule

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.LocalDate

internal object CampusAcademicReads {
    val gate = AcademicReadGate(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), SystemClock::elapsedRealtime)

    suspend fun report(ctx: Context, login: CampusLogin, today: LocalDate, kind: String, semester: String,
        term: String, call: CampusCall, gate: AcademicReadGate): SchoolDelivery {
        val key = SchoolReadKey(login.user, today, term, kind, semester, CampusSession.readEpoch)
        return gate.read(key) {
            val req = CampusQuery("academic",today,"xz","0102").json(today).apply {
                addProperty("kind",kind)
                if (semester.isNotEmpty()) addProperty("semester",semester)
            }
            val raw = call(ctx.applicationContext,login,req).trim()
            val data = readAcademicReport(raw, fresh = true)
            SchoolRead(raw,data != null && data.date == today.toString() && data.missingBatches == 0 &&
                (semester.isEmpty() || data.semester == semester))
        }
    }

    private fun kind(plan: CampusQuery) = if (plan.action == "grades" && plan.level) "level" else plan.action
    private val otherSchoolReads = setOf("schedule","week","rooms","profile","plan","certificates","lookup")

    fun isSchoolRead(action: String) = action in gradeTabs || action == "overview" || action in otherSchoolReads

    /** Other-campus services, authentication and external model calls do not pass through the gate. */
    suspend fun tool(ctx: Context, login: CampusLogin?, today: LocalDate, plan: CampusQuery, term: String,
        call: CampusCall, gate: AcademicReadGate): SchoolDelivery {
        val keyKind = kind(plan)
        if (login != null && (keyKind in gradeTabs || plan.action == "overview")) {
            val epoch = CampusSession.readEpoch
            var summary = "{}"
            val notices = mutableListOf<String>()
            for (part in if (plan.action == "overview") listOf("grades","exams") else listOf(keyKind)) {
                if (CampusSession.readEpoch != epoch || CampusSession.current(ctx)?.user != login.user)
                    return SchoolDelivery(null, "校园账号已更改，本次教务查询已停止。")
                val reply = report(ctx,login,today,part,"",term,call,gate)
                if (reply.notice.isNotBlank()) notices += reply.notice
                val raw = reply.value?.raw ?: return reply
                val data = readAcademicReport(raw,fresh=true)
                    ?: return reply.copy(value=SchoolRead(if (raw.trimStart().startsWith("{"))
                        "教务结果未能核实，诊断码 " + academicFormatCode(raw,part) + "。" else raw))
                if (plan.action != "overview") return reply.copy(value=SchoolRead(summaryText(data,part),reply.value.complete))
                if (!reply.value.complete) return SchoolDelivery(SchoolRead("本次教务概览未能完整核实，保留上次概览。"),reply.notice)
                summary=data.mergeOverview(summary,part)
            }
            return SchoolDelivery(SchoolRead(summary,true),notices.distinct().joinToString(" "))
        }
        val req = plan.json(today)
        if (login != null && plan.action in otherSchoolReads) {
            return gate.read(SchoolReadKey(login.user,today,term,plan.action,req.toString(),CampusSession.readEpoch)) {
                // These older tools return free text, not an independently verifiable success marker.
                // Debounce an identical read, but never replay an error or partial response as a success.
                SchoolRead(call(ctx.applicationContext,login,req))
            }
        }
        return SchoolDelivery(SchoolRead(call(ctx,login,req)))
    }

    private fun summaryText(data: AcademicReport, kind: String): String = buildList {
        if (data.missingBatches > 0) add("仅取得部分考试批次，请到官方教务核对。")
        if (data.selectionLog) add("以下为选课操作记录，不等同于最终选课结果。")
        data.rows.take(12).forEach { row -> add(row.entries.joinToString("  ") { (label,value) -> "$label：$value" }) }
        if (data.rows.size > 12) add("仅显示前 12 条，请到成绩页查看完整记录。")
        if (data.rows.isEmpty()) add(data.emptyReason ?: "暂无相关记录")
        if (kind=="grades" && data.gpa != null) add("加权绩点 " + data.gpa + "　学分 " + (data.credits ?: "—"))
    }.joinToString("\n")
}
