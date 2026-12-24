package com.njfu.schedule

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.LocalDate

private fun JsonElement?.textValue(): String? =
    this?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString?.trim()?.takeIf { it.isNotEmpty() }

internal data class AcademicReport(
    val rows: List<Map<String, String>>, val date: String?, val gpa: String?, val credits: String?,
    val exams: String?, val semester: String?, val emptyReason: String?, val selectionLog: Boolean = false,
    val missingBatches: Int = 0
) {
    fun matches(search: String): List<Map<String, String>> {
        val needle = search.trim()
        return if (needle.isEmpty()) rows else rows.filter { r -> r.values.any { it.contains(needle, ignoreCase = true) } }
    }

    fun mergeOverview(previous: String, kind: String): String {
        val fields = readAcademicOverview(previous).toMutableMap()
        if (kind == "grades") {
            gpa?.let { fields["gpa"] = it }
            credits?.let { fields["credits"] = it }
        } else if (kind == "exams" && date != null && exams != null && missingBatches == 0) {
            fields["exams"] = exams
            fields["date"] = date
        }
        return JsonObject().apply { fields.forEach { (k,v) -> addProperty(k,v) } }.toString()
    }
}

internal fun readAcademicOverview(raw: String): Map<String,String> = runCatching {
    val o = JsonParser.parseString(raw).asJsonObject
    listOf("gpa","credits","exams","date").mapNotNull { key -> o[key].textValue()?.let { key to it } }.toMap()
}.getOrDefault(emptyMap())

/** Invalid data is not an empty result: callers must retain the last good cache on failure. */
internal fun readAcademicReport(raw: String?, fresh: Boolean = false): AcademicReport? = runCatching {
    val o = raw?.let { JsonParser.parseString(it).asJsonObject } ?: return null
    if (o.has("error") && !o["error"].isJsonNull || o["ok"]?.toString() == "false") return null
    val items = o["items"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    val rows = items.map { element ->
        if (!element.isJsonObject) return null
        val row = element.asJsonObject.entrySet().mapNotNull { (k,v) -> v.textValue()?.let { k to it } }.toMap()
        if (row.isEmpty()) return null
        row
    }
    val date = o["date"].textValue()?.let { runCatching { LocalDate.parse(it).toString() }.getOrNull() }
    // Every current backend response is dated. Undated legacy records are display-only.
    if (fresh && date == null) return null
    AcademicReport(rows, date, o["gpa"].textValue(), o["credits"].textValue(), o["exams"].textValue(),
        o["semester"].textValue(), o["emptyReason"].textValue(), o["selectionLog"]?.toString() == "true",
        o["missingBatches"]?.asInt ?: 0)
}.getOrNull()

/** Diagnostic for a rejected report: fixed shape codes only. Never display its values. */
internal fun academicFormatCode(raw: String, kind: String): String {
    val prefix = when(kind) { "selection" -> "S4"; "exams" -> "E4"; else -> "A4" }
    val shape = runCatching {
        val obj = JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
            ?: return@runCatching "W"
        if (obj.has("error") && !obj["error"].isJsonNull || obj["ok"]?.toString() == "false") return@runCatching "F"
        val list = obj["items"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return@runCatching "I"
        if (list.any { !it.isJsonObject || it.asJsonObject.entrySet().none { cell -> cell.value.textValue() != null } }) "R"
        else if (obj["date"].textValue()?.let { runCatching { LocalDate.parse(it) }.getOrNull() } == null) "D"
        else "U"
    }.getOrDefault("W")
    return "$prefix-$shape"
}

internal fun academicTerms(date: LocalDate): List<String> {
    val start = if (date.monthValue >= 8) date.year else date.year - 1
    val spring = date.monthValue in 2..7
    val current = start * 2 + if (spring) 1 else 0
    return (current + 1 downTo current - 9).map { term ->
        val year = term / 2
        "$year-${year+1}-${term%2+1}"
    }
}

internal data class AcademicRequest(val user: String, val kind: String, val revision: Int, val date: LocalDate,
    val semester: String = "") {
    fun stillCurrent(visible: AcademicRequest?, authenticatedUser: String?) =
        this == visible && user == authenticatedUser
}
