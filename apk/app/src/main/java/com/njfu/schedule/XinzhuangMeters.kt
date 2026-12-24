package com.njfu.schedule

import com.google.gson.JsonParser

internal const val XZ_OTHER = "本部其他公寓用电"
internal const val XZ_STUDENT_LIGHT = "本部研楼及9-13栋照明"
internal const val XZ_XUANWU = "本部玄武公寓电费"
private val chineseFloors = listOf("九","十","十一","十二","十三")
private val paired = (1..8) + listOf(14,15,17,18,22,23,24)

internal data class XzMeter(val number:Int, val light:Boolean) {
    val title get() = if (light) "照明" else "空调"
    val building get() = number.toString().padStart(2,'0') + "栋"
    fun alternatives(dorm:Dorm):List<Dorm> = when {
        number in paired -> listOf(dorm.copy(building=building + if(light) "空调" else "照明"))
        number !in 9..13 -> emptyList()
        light -> listOf(dorm.copy(service=XZ_OTHER,building=building+"空调"))
        // The official selector lists these buildings under two distinct projects.
        // Preserve a previously selected alternative for the same room.
        else -> listOf(dorm.copy(service=XZ_STUDENT_LIGHT,building="学生公寓" + number + "幢"),
            dorm.copy(service=XZ_XUANWU,building=chineseFloors[number-9]+"栋照明"))
    }
}

// The dorm picker names a physical building. Keep the exact school option
// (including the meter suffix) only for requests to the official form.
internal fun dormBuildingLabel(service:String, building:String):String =
    if (service==XZ_OTHER) building.removeSuffix("空调").removeSuffix("照明") else building

internal fun Dorm.xzMeter():XzMeter? {
    return when(service) {
        XZ_OTHER -> {
            val match = Regex("([0-9]{2})栋(照明|空调)").matchEntire(building) ?: return null
            XzMeter(match.groupValues[1].toInt(), match.groupValues[2]=="照明")
        }
        XZ_STUDENT_LIGHT -> Regex("学生公寓(9|1[0-3])幢").matchEntire(building)?.let {
            XzMeter(it.groupValues[1].toInt(),true)
        }
        XZ_XUANWU -> chineseFloors.indexOfFirst { building==it+"栋照明" }.takeIf { it>=0 }?.let { XzMeter(it+9,true) }
        else -> null
    }
}

// The other-apartments AC meters for 9–13 pair with the student-apartment
// lighting service. A manually selected Xuanwu lighting project takes priority.
internal val xzBuildings = linkedMapOf(
    XZ_OTHER to ((1..18).toList() + (22..25).toList()).flatMap { n ->
        val base = n.toString().padStart(2,'0')+"栋"
        when(n) {
            in 9..13 -> listOf(base+"空调")
            16,25 -> listOf(base+"照明")
            else -> listOf(base+"照明",base+"空调")
        }
    } + listOf("留学生楼") + (1..7).map { "南大山"+it+"栋" } +
        listOf("南大山教师楼","研究生A栋","研究生B栋"),
    XZ_STUDENT_LIGHT to (9..13).map { "学生公寓"+it+"幢" } +
        listOf("研究生A幢","研究生B幢","工培中心宿舍楼"),
    XZ_XUANWU to listOf("19栋","20栋","21栋") + chineseFloors.map { it+"栋照明" }
)
internal val xzGroupLabels = linkedMapOf(XZ_OTHER to "其他公寓", XZ_STUDENT_LIGHT to "研究生楼及9–13幢照明", XZ_XUANWU to "玄武公寓")

internal fun Dorm.companionReading(existing:List<PowerRecord>):PowerRecord? {
    val options = xzMeter()?.alternatives(this) ?: return null
    return existing.firstOrNull { it.dorm in options }
        ?: options.firstOrNull { it.service == service || service == XZ_STUDENT_LIGHT ||
            (service == XZ_OTHER && it.service == XZ_STUDENT_LIGHT) }?.let { PowerRecord(it) }
}

internal fun PowerRecord.packMeters(other:PowerRecord?):String {
    if(other == null) return encode()
    return JsonParser.parseString(encode()).asJsonObject.apply {
        add("otherMeter",JsonParser.parseString(other.encode()))
    }.toString()
}

internal fun PowerRecord.restoreOther(raw:String?):PowerRecord? {
    val old = runCatching {
        PowerRecord.parse(JsonParser.parseString(raw).asJsonObject["otherMeter"]?.toString())
    }.getOrNull()
    return dorm.companionReading(listOfNotNull(old))
}
