package com.njfu.schedule

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal const val APPLY = "njfu_zhxg_leave_apply"
internal const val LEAVE = "njfu_zhxg_leave_action"
internal const val LIBRARY = "njfu_lib_action"
internal const val SHUTTLE = "njfu_bus_action"
internal const val SPORT = "njfu_badminton_action"
internal const val MODULES = "njfu_jw_modules"
internal const val PAGE = "njfu_jw_page"
internal const val REFRESH = "njfu_refresh_login"

internal data class CampusTask(val title:String, val tool:String, val op:String="", val picker:String="")
internal val campusTasks = listOf(
    CampusTask("请假申请",APPLY), CampusTask("续假",APPLY,picker="extend"),
    CampusTask("销假",LEAVE,"report_back","leave"), CampusTask("提交请假草稿",LEAVE,"submit_draft","draft"),
    CampusTask("撤回请假",LEAVE,"withdraw","leave"), CampusTask("撤销请假",LEAVE,"cancel","leave"),
    CampusTask("删除请假草稿",LEAVE,"delete_draft","draft"),
    CampusTask("撤回销假",LEAVE,"withdraw_report_back","leave"), CampusTask("撤销销假",LEAVE,"cancel_report_back","leave"),
    CampusTask("图书续借",LIBRARY,"renew","renew"), CampusTask("取消图书预约",LIBRARY,"cancel_request","cancel_request"),
    CampusTask("预约班车",SHUTTLE,"book_regular","regular"), CampusTask("周五免费班车",SHUTTLE,"book_friday_free","friday_free"),
    CampusTask("取消班车预约",SHUTTLE,"cancel","rides"),
    CampusTask("预约羽毛球场",SPORT,"book","book"), CampusTask("取消羽毛球预约",SPORT,"cancel","bookings"),
    CampusTask("加入候补",SPORT,"join_waitlist","join_waitlist"), CampusTask("取消候补",SPORT,"cancel_waitlist","waitlist"),
    CampusTask("确认候补",SPORT,"confirm_waitlist","waitlist"), CampusTask("羽球通知全部已读",SPORT,"read_notifications"),
    CampusTask("教务模块",MODULES,picker="modules"), CampusTask("教务只读页面",PAGE,picker="modules"),
    CampusTask("刷新校园会话",REFRESH)
)

internal fun taskFor(q:String): CampusTask? {
    val s = q.lowercase()
    val exact = campusTasks.firstOrNull { it.tool in s || it.title == s }
    if (exact != null) return exact
    val tool = when {
        "销假" in s || "请假" in s && Regex("撤|草稿|取消").containsMatchIn(s) -> LEAVE
        "请假" in s || "续假" in s || Regex("请.{1,4}天假").containsMatchIn(s) -> APPLY
        Regex("图书|借书|续借").containsMatchIn(s) -> LIBRARY
        Regex("班车|校车|约车").containsMatchIn(s) -> SHUTTLE
        Regex("羽毛球|羽球|约球|候补").containsMatchIn(s) -> SPORT
        else -> return null
    }
    val op = when {
        tool == LEAVE && "销假" in s && "撤回" in s -> "withdraw_report_back"
        tool == LEAVE && "销假" in s && ("撤销" in s || "取消" in s) -> "cancel_report_back"
        "撤回" in s -> "withdraw"
        "删除" in s || "删草稿" in s -> "delete_draft"
        "提交" in s && "草稿" in s -> "submit_draft"
        "取消" in s && "候补" in s -> "cancel_waitlist"
        "取消" in s && tool == LIBRARY -> "cancel_request"
        "取消" in s || "撤销" in s -> "cancel"
        "候补" in s -> if ("确认" in s) "confirm_waitlist" else "join_waitlist"
        "周五" in s || "免费" in s -> "book_friday_free"
        else -> ""
    }
    return campusTasks.firstOrNull { it.tool == tool && (op.isEmpty() || op == it.op) &&
        (tool != APPLY || ("续假" in s) == (it.picker == "extend")) }
}

@Composable
private fun DateField(label:String, value:String, timed:Boolean=true, changed:(String)->Unit) {
    val ctx = LocalContext.current
    val day = LocalDate.parse(value.take(10))
    OutlinedButton({
        DatePickerDialog(ctx,{ _, y,m,d ->
            val chosen = LocalDate.of(y,m+1,d).toString()
            if (!timed) changed(chosen) else {
                val initial = LocalTime.parse(value.takeLast(5))
                TimePickerDialog(ctx,{ _,h,min ->
                    changed(chosen+" "+LocalTime.of(h,min).format(DateTimeFormatter.ofPattern("HH:mm")))
                },initial.hour,initial.minute,true).show()
            }
        },day.year,day.monthValue-1,day.dayOfMonth).show()
    },Modifier.fillMaxWidth()) { Text("$label   $value") }
}

@Composable
internal fun TaskPanel(initial:CampusTask?, date:LocalDate, login:CampusLogin?, call:CampusCall,
                       signIn:()->Unit, close:()->Unit) {
    var selected by remember { mutableStateOf(initial) }
    val task = selected
    if (task == null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text("选择要办理的事项。核对后还需本人确认，聊天内容不会直接提交。")
            campusTasks.groupBy { it.tool }.forEach { (tool, actions) ->
                Text(when(tool) {
                    APPLY -> "请假与续假"; LEAVE -> "请假单管理"; LIBRARY -> "图书馆"; SPORT -> "淮安羽毛球"
                    SHUTTLE -> "白马班车"; REFRESH -> "统一认证"; else -> "教务"
                },fontWeight=FontWeight.Bold,modifier=Modifier.padding(top=16.dp))
                actions.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth()) {
                        pair.forEach { item -> TextButton({selected=item},Modifier.weight(1f)) { Text(item.title) } }
                        if (pair.size==1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        return
    }
    key(task) {
        val ctx = LocalContext.current
        val keyboard = LocalSoftwareKeyboardController.current
        val scope = rememberCoroutineScope()
        val applying = task.tool == APPLY
        val returning = task.op == "report_back"
        val dated = task.picker in setOf("regular","friday_free","book","join_waitlist")
        val page = task.picker == "modules"
        var day by remember { mutableStateOf(date.toString()) }
        var start by remember { mutableStateOf("$date 08:00") }
        var end by remember { mutableStateOf("$date 21:00") }
        var returned by remember { mutableStateOf("$date "+LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))) }
        var leaveCode by remember { mutableStateOf("") }
        var category by remember { mutableStateOf("事假") }
        var reason by remember { mutableStateOf("") }
        var destination by remember { mutableStateOf("") }
        var phone by remember { mutableStateOf("") }
        var needsPhone by remember { mutableStateOf(false) }
        var seat by remember { mutableStateOf("") }
        var draft by remember { mutableStateOf(false) }
        var parent by remember { mutableStateOf(false) }
        var service by remember { mutableStateOf("jwxt") }
        var items by remember { mutableStateOf(emptyList<JsonObject>()) }
        var picked by remember { mutableStateOf<JsonObject?>(null) }
        var note by remember { mutableStateOf("") }
        var ticket by remember { mutableStateOf("") }
        var finished by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var auth by remember { mutableStateOf(false) }
        val scroll = rememberScrollState()
        val choice = picked?.get("label")?.asString.orEmpty()
        val friday = task.op == "book_friday_free"
        val summary = listOfNotNull(
            task.title + if(draft) " · 仅存草稿" else "",
            if(applying) "$category · $start 至 $end\n目的地  $destination" else null,
            if(returning) "返校时间  $returned" else null,
            if(dated) day else null, choice.takeIf { it.isNotBlank() },
            if(friday) "座位号  $seat" else null,
            if(reason.isNotBlank()) "事由  $reason" else null
        ).joinToString("\n")
        fun request(stage:String) {
            if (busy || login == null || finished || stage=="commit" && ticket.isBlank()) return
            keyboard?.hide()
            val req = JsonObject().apply {
                addProperty("action","task"); addProperty("stage",stage)
                when(stage) {
                    "commit" -> addProperty("ticket",ticket)
                    "options" -> { addProperty("kind",task.picker); addProperty("date",day) }
                    "refresh" -> addProperty("service",service)
                    "page" -> addProperty("path",picked!!.getAsJsonObject("values")["path"].asString)
                    "preview" -> {
                        addProperty("tool",task.tool)
                        val args = picked?.getAsJsonObject("values")?.deepCopy() ?: JsonObject()
                        if (task.op.isNotEmpty()) args.addProperty("action",task.op)
                        if (dated) args.addProperty("date",day)
                        if (applying) {
                            args.addProperty("startTime",start); args.addProperty("endTime",end)
                            args.addProperty("destination",destination.trim()); args.addProperty("category",category)
                            args.addProperty("parentNotified",parent)
                            if(leaveCode.isNotBlank()) args.addProperty("leaveTypeCode",leaveCode.trim())
                        }
                        if (returning) args.addProperty("returnTime",returned)
                        if (returning || applying) args.addProperty("saveDraft",draft)
                        if (applying || friday) args.addProperty("reason",reason.trim())
                        if (friday) args.addProperty("seatNo",seat.trim())
                        if (phone.isNotBlank()) args.addProperty("phone",phone.trim())
                        add("args",args)
                    }
                }
            }
            busy=true; note=""; ticket=""
            scope.launch {
                try {
                    if (CampusSession.current(ctx)?.user != login.user) { auth=true; return@launch }
                    val raw = call(ctx,login,req)
                    if (CampusSession.current(ctx)?.user != login.user) { auth=true; return@launch }
                    val result = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                    auth = raw.startsWith("REAUTH:")
                    note = result?.get("message")?.asString ?: raw.removePrefix("REAUTH:")
                    if(note.contains("填写联系电话")) needsPhone=true
                    if(stage=="options" && result!=null) {
                        items=result.getAsJsonArray("items").map { it.asJsonObject }
                        if(items.isEmpty()) note="校方没有返回可选记录。"
                        else note=result["note"]?.asString.orEmpty()
                    }
                    ticket=result?.get("ticket")?.asString.orEmpty()
                    if(stage=="commit") {
                        finished=true
                        if(result?.get("finished")?.asBoolean != true) note+="\n请先核对校方记录，避免重复提交。"
                    }
                    if (ticket.isNotEmpty() || finished) scroll.scrollTo(0)
                } finally { busy=false }
            }
        }
        LaunchedEffect(task,login) {
            if(login!=null && task.picker.isNotBlank() && !dated) request("options")
        }
        BackHandler(enabled=busy || ticket.isNotBlank()) { if(!busy) { ticket=""; note="" } }
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(task.title, style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
            if (login==null || auth) {
                Text("请在校园账号页完成验证，再返回办理。")
                Button(signIn) { Text("登录校园账号") }
            } else if (ticket.isNotEmpty() || finished) {
                Text(if(finished) "办理结果" else "请核对以下信息，尚未提交",fontWeight=FontWeight.Bold)
                Text(summary)
                if(note.isNotBlank()) Text(note)
                if(!finished) {
                    Text("确认后将向学校发送本次操作。信息有误请返回修改。")
                    Button({request("commit")},Modifier.fillMaxWidth(),enabled=!busy) {
                        Text(if(draft) "确认保存草稿" else "确认办理 · "+task.title)
                    }
                    OutlinedButton({ticket="";note=""},Modifier.fillMaxWidth()) { Text("返回修改") }
                } else Button(close) { Text("完成") }
            } else if(busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在与学校系统通信，请等待结果。")
            } else {
                if(dated) DateField("日期",day,false) { day=it; picked=null; items=emptyList(); note="" }
                if(task.picker.isNotEmpty()) {
                    OutlinedButton({items=emptyList();picked=null;request("options")}) {
                        Text(if(dated) "查询当日可选时段" else "刷新可选记录")
                    }
                    if(picked!=null) {
                        Text(choice,fontWeight=FontWeight.Bold)
                        TextButton({picked=null;note=""}) { Text("重新选择") }
                    } else if(items.isNotEmpty()) {
                        Text("请选择一项")
                        Column(Modifier.heightIn(max=240.dp).verticalScroll(rememberScrollState())) {
                            items.forEach { item ->
                                TextButton({picked=item},Modifier.fillMaxWidth()) { Text(item["label"].asString) }
                            }
                        }
                    }
                }
                if(applying) {
                    ChoiceRow(listOf("事假","病假","因公","其他").associateWith{it},category,true) {category=it}
                    DateField("离校",start) {start=it}
                    DateField("返校",end) {end=it}
                    if ("leaveTypeCode" in note || leaveCode.isNotBlank())
                        CampusField("请假类型代码（按下方提示填写）",leaveCode) {leaveCode=it.take(32)}
                    CampusField("外出地点",destination) { destination=it.take(200) }
                }
                if(returning) DateField("实际返校",returned) {returned=it}
                if(friday) CampusField("座位号，如 01",seat) {seat=it.take(8)}
                if(applying || friday) CampusField("事由",reason) { reason=it.take(300) }
                if(applying || task.tool==SHUTTLE && dated)
                    CampusField(if(needsPhone) "联系电话（必填）" else "电话（选填，默认用学校档案）",phone) { phone=it.take(24) }
                if(applying || returning) Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(draft,{draft=it}); Text("仅保存草稿，不提交审批")
                }
                if(applying) Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(parent,{parent=it}); Text("本人承诺家长已知悉并对本人请假期间安全负责")
                }
                if(note.isNotBlank()) Text(note)
                if(task.tool==REFRESH) {
                    ChoiceRow(mapOf("jwxt" to "教务","ehall" to "办事大厅","zhxg" to "智慧学工"),service,true){service=it}
                    Button({request("refresh")}) { Text("使用当前登录状态刷新") }
                } else if(page) {
                    Button({request("page")}, enabled=picked!=null) { Text("查看所选页面") }
                } else {
                    val ready = (!needsPhone || phone.isNotBlank()) && (task.picker.isBlank() || picked!=null) &&
                        (!applying || parent && destination.isNotBlank() && reason.isNotBlank() && start<end) &&
                        (!friday || seat.isNotBlank() && reason.isNotBlank())
                    if(applying && start>=end) Text("返校时间须晚于离校时间。")
                    Button({request("preview")}, Modifier.fillMaxWidth(),enabled=ready) { Text("核对信息（不提交）") }
                }
            }
            if(!busy && !finished) TextButton({selected=null}) { Text("返回办理列表") }
        }
    }
}
