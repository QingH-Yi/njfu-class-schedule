package com.njfu.schedule

import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.lifecycle.repeatOnLifecycle
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PowerReading(th: AppColors, autoRefresh: Boolean = false, allowRefresh: Boolean = true) {
    val power = LocalPower.current
    val record = power.record
    val owner = LocalLifecycleOwner.current
    val hostView = androidx.compose.ui.platform.LocalView.current
    if (autoRefresh && record != null) {
        LaunchedEffect(owner, hostView, power, record.dorm) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val root = hostView.rootView.findViewById<ViewGroup>(android.R.id.content) ?: return@repeatOnLifecycle
                visibleMeterLoop({power.enterHome(root)}, {power.onHome(); power.nextHomeCheck()}, power::onHomeInactive)
            }
        }
    }
    if (record == null) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.Bolt,null,Modifier.size(40.dp).background(th.accent.copy(alpha=.15f),
                RoundedCornerShape(14.dp)).padding(8.dp),tint=th.accent)
            Text("尚未绑定宿舍。首次在南林智慧校园确认房间后，首页会显示校方读数。", color = th.textSecondary, fontSize = 14.sp)
        }
    } else if (record.dorm.xzMeter() != null) {
        SplitMeterReadings(power, th, allowRefresh, autoRefresh)
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val amount=record.value.toDoubleOrNull()
            val low = amount != null && (amount < 0 || (record.unit == "度" && amount <= 10.0))
            val tint = if (low) MaterialTheme.colorScheme.error else th.cardColors[5 % th.cardColors.size].second
            Icon(Icons.Default.Bolt,null,Modifier.size(38.dp).background(tint.copy(alpha=.14f),
                RoundedCornerShape(13.dp)).padding(7.dp),tint=tint)
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(record.dorm.building + " · " + record.dorm.room, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(record.updatedLabel() + (record.daysLeft()?.let { " · 约可用 " + it + " 天" } ?: ""),
                    color = th.textSecondary, fontSize = 11.sp, lineHeight = 16.sp)
                record.fee?.let { Text("电费余额 " + it + " 元", color = th.textSecondary, fontSize = 12.sp) }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(record.readingLabel(), fontSize = 19.sp, fontWeight = FontWeight.Bold,color = tint)
                if(amount != null) Text(when { amount < 0 -> "已欠费"; record.unit == "元" -> "电费余额"; low -> "电量偏低"; else -> "剩余电量" },
                    color=tint,fontSize=11.sp,lineHeight=16.sp)
            }
            if (allowRefresh && autoRefresh && power.busy && !power.needsLogin) {
                TextButton(onClick=power::cancelHomeRead) { Text("停止") }
            } else if (allowRefresh) IconButton(enabled = !power.busy && !power.needsLogin,
                onClick = { if (autoRefresh) power.onHome(force=true) else power.start(restart=true) }) {
                if (power.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Box(Modifier.semantics { contentDescription = "刷新宿舍电量" }) {
                    SheetIcon(SheetGlyph.Refresh, th.textSecondary, 20.dp)
                }
            }
        }
    }
    if (record != null && power.status.isNotBlank() && !power.status.startsWith("已更新")) {
        Text(if (autoRefresh && power.needsLogin) "需要学校验证，点「去登录」即可继续，宿舍设置已保留。" else power.status,
            fontSize = 13.sp, color = th.textSecondary)
    }
}

@Composable
private fun SplitMeterReadings(power:DormPower, th:AppColors, allowRefresh:Boolean, home:Boolean) {
    val readings = power.readings
    val first = power.record?.dorm ?: return
    val ac = readings.firstOrNull { it.dorm.xzMeter()?.light == false }?.dorm
    val choices = ac?.xzMeter()?.alternatives(ac).orEmpty()
    var choosing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            val building = when (first.service) {
                XZ_STUDENT_LIGHT -> first.building
                XZ_XUANWU -> "玄武公寓" + first.building.removeSuffix("照明")
                else -> "其他公寓 · " + first.xzMeter()!!.building
            }
            Text("新庄 · " + building + " · " + first.room,
                Modifier.weight(1f),fontWeight=FontWeight.Medium,fontSize=14.sp)
            if (home && allowRefresh && power.busy) TextButton(power::cancelHomeRead) { Text("停止") }
        }
        readings.forEach { r ->
            HorizontalDivider(color=th.divider.copy(alpha=.5f))
            val kind = r.dorm.xzMeter()!!.title
            val amount = r.value.toDoubleOrNull()
            val warning = when {
                amount == null -> ""
                amount < 0 -> "已欠费"
                r.unit == "度" && amount <= 10 -> "电量偏低"
                else -> ""
            }
            val tint = if(warning.isNotBlank()) MaterialTheme.colorScheme.error else th.accent
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(kind + if(r.unit=="元") "电费余额" else "剩余电量",
                    Modifier.weight(1f),fontSize=14.sp,fontWeight=FontWeight.Medium)
                Text(r.readingLabel(),color=tint,fontSize=18.sp,fontWeight=FontWeight.Bold)
                if (allowRefresh) IconButton(enabled=!power.busy && !power.needsLogin,
                    onClick={ if(home) power.onHome(force=true,only=r.dorm) else power.start(restart=true,target=r.dorm) }) {
                    Box(Modifier.semantics { contentDescription="刷新"+kind+"电量" }) {
                        SheetIcon(SheetGlyph.Refresh,th.textSecondary,20.dp)
                    }
                }
            }
            val details = listOfNotNull(warning.takeIf { it.isNotEmpty() }, r.fee?.let { "余额 $it 元" },
                r.daysLeft()?.let { "约可用 $it 天" }, r.updatedLabel(),power.failures[r.dorm])
            Text(details.joinToString(" · "),fontSize=12.sp,lineHeight=17.sp,color=th.textSecondary)
        }
        if(home && choices.size>1) {
            val light = readings.firstOrNull { it.dorm.xzMeter()?.light == true }
            TextButton({choosing=true},enabled=!power.busy) {
                Text("照明来源")
            }
            if(choosing) AlertDialog(onDismissRequest={choosing=false}, title={Text("选择照明项目")},
                text={Column {
                    Text("宿舍仍为其他公寓。校方将 9–13 栋的照明另列，切换照明来源不改变空调读数。")
                    choices.forEach { option ->
                        TextButton({choosing=false;power.chooseLighting(option)}) {
                            val group = if (option.service==XZ_STUDENT_LIGHT) "研究生楼及9-13幢照明" else "玄武公寓"
                            Text((if (light?.dorm==option) "当前 · " else "")+option.building+"（"+group+"）")
                        }
                    }
                }},confirmButton={TextButton({choosing=false}) { Text("取消") }})
        }
    }
}

@Composable
internal fun DormEditor(power: DormPower, fromHome:Boolean=false, official:(()->Unit)?=null, onSaved:(()->Unit)?=null, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val existing = power.record?.dorm
    var service by remember { mutableStateOf(existing?.service ?: XZ_OTHER) }
    var building by remember { mutableStateOf(existing?.building.orEmpty()) }
    var floor by remember { mutableStateOf(existing?.floor.orEmpty()) }
    var room by remember { mutableStateOf(existing?.room.orEmpty()) }
    fun clean(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
        .replace(Regex("\\s+"), "").replace('–','-').replace('—','-')
    val dorm = Dorm(clean(service),clean(building),clean(room),clean(floor))
    var custom by remember { mutableStateOf(existing != null && existing.service !in xzBuildings) }
    var groupOpen by remember { mutableStateOf(false) }
    var buildingOpen by remember { mutableStateOf(false) }
    fun selectService(next:String) {
        if(service!=next) {
            service=next
            building=""
            floor=""
            room=""
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val profile = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                        val data = CharArray(2049)
                        var n = 0
                        while (n < data.size) {
                            val count = reader.read(data,n,data.size-n)
                            if (count <= 0) break
                            n += count
                        }
                        require(n < data.size)
                        Dorm.parse(JsonParser.parseString(String(data,0,n)).asJsonObject)
                    }
                }.getOrNull()
            }
            if (profile != null) {
                custom = profile.service !in xzBuildings
                service = profile.service
                building = profile.building
                floor = profile.floor
                room = profile.room
            } else Toast.makeText(context, "没有找到有效的宿舍信息", Toast.LENGTH_SHORT).show()
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("选择宿舍") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceRow(linkedMapOf(false to "新庄校区",true to "其他校区 / 手填"),custom) {
                if(custom!=it) {
                    custom=it
                    selectService(if(it) "" else XZ_OTHER)
                }
            }
            if (!custom) {
                Text("电费项目",fontSize=13.sp)
                Box {
                    OutlinedButton({groupOpen=true},Modifier.fillMaxWidth()) {
                        Text(xzGroupLabels[service] ?: "选择项目")
                    }
                    DropdownMenu(groupOpen,{groupOpen=false}) {
                        xzGroupLabels.forEach { (key,title) ->
                            DropdownMenuItem({Text(title)},{groupOpen=false; selectService(key)})
                        }
                    }
                }
                Text("楼栋",fontSize=13.sp)
                Box {
                    OutlinedButton({buildingOpen=true},Modifier.fillMaxWidth()) {
                        Text(dormBuildingLabel(service,building).ifBlank { "选择楼栋" })
                    }
                    DropdownMenu(buildingOpen,{buildingOpen=false},modifier=Modifier.heightIn(max=290.dp)) {
                        xzBuildings[service].orEmpty().distinctBy { dormBuildingLabel(service,it) }.forEach { item ->
                            DropdownMenuItem({Text(dormBuildingLabel(service,item))},{
                                buildingOpen=false
                                if(dormBuildingLabel(service,building)!=dormBuildingLabel(service,item)) {
                                    building=item; room=""; floor=""
                                }
                            })
                        }
                    }
                }
            } else {
                Text("按学校页面填写项目和楼栋全称。楼层只在有单独选项时填写。",fontSize=13.sp)
                CampusField("电费项目名称",service) { service = it.take(50) }
                TextButton({ selectService(BAIMA_SERVICE) }) { Text(BAIMA_SERVICE, fontSize = 13.sp) }
                CampusField("楼栋",building) { building = it.take(30) }
                CampusField("楼层（可选）",floor) { floor = it.take(12) }
            }
            CampusField("房间号",room) { room = it.take(24) }
            if (dorm.companionReading(power.readings)!=null)
                Text("首页同时显示照明和空调，两路分别刷新。",fontSize=13.sp)
            if(official!=null) TextButton({dismiss();official()}) { Text("去一卡通网页选宿舍") }
            TextButton({ pick.launch(arrayOf("application/json","text/plain","application/octet-stream")) }) { Text("导入宿舍配置文件") }
            if (existing != null) TextButton({ power.forget(); dismiss() }) { Text("取消绑定并清除余电记录") }
        }
    }, confirmButton = {
        Button(enabled = dorm.valid(), onClick = {
            dismiss()
            if(fromHome || onSaved!=null) power.bindFromHome(dorm) else power.bind(dorm)
            onSaved?.invoke()
        }) { Text("保存并查询") }
    }, dismissButton = { TextButton(dismiss) { Text("取消") } })
}

@Composable
private fun OfficialAccountLink() {
    val ctx = LocalContext.current
    TextButton(onClick = {
        val board = ctx.getSystemService(android.content.ClipboardManager::class.java)
        board.setPrimaryClip(android.content.ClipData.newPlainText("微信服务号","南林智慧校园"))
        val app = ctx.packageManager.getLaunchIntentForPackage("com.tencent.mm")
        if (app != null) runCatching { ctx.startActivity(app) }
        Toast.makeText(ctx, "服务号名称已复制，请在微信中搜索「南林智慧校园」。", Toast.LENGTH_SHORT).show()
    }) { Text("复制微信服务号名") }
}

/** A visible composable can remain mounted while another app (e.g. SMS) is in front. */
internal fun observeMeterPage(lifecycle: Lifecycle, open: () -> Unit, pause: () -> Unit,
    resume: () -> Unit, close: () -> Unit): () -> Unit {
    var opened = false
    val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> if (opened) resume() else { opened = true; open() }
            Lifecycle.Event.ON_PAUSE -> if (opened) pause()
            else -> Unit
        }
    }
    lifecycle.addObserver(observer)
    return { lifecycle.removeObserver(observer); if (opened) close() }
}

@Composable
internal fun IcardPage(power: Boolean, th: AppColors, onBills: (() -> Unit)? = null, onAccount: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val session = LocalPower.current
    var edit by remember { mutableStateOf(false) }
    if (!remember { SchoolSession.isolated() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (power) PowerReading(th, allowRefresh = false)
            if (power && !session.canRemember && onAccount != null) TextButton(onAccount) { Text("登录校园账号以记住宿舍") }
            Text(SchoolSession.UPDATE_WEBVIEW, color = th.textSecondary)
            Text("也可打开学校的官方入口查看。外部浏览器或微信有自己的登录状态，查询结果不会自动写回本应用。", fontSize = 13.sp)
            Button({ visit(ctx, ICARD_HOME) }) { Text("用浏览器打开南林智慧校园") }
            if (power) TextButton({ edit = true }) { Text("管理已绑定宿舍") }
            OfficialAccountLink()
            if (power && onBills != null) TextButton(onBills) { Text("缴费记录") }
        }
        if (edit) DormEditor(session) { edit = false }
        return
    }
    var confirmExit by remember { mutableStateOf(false) }
    val browser = remember(session,session.revision) { session.view() }
    BackHandler(enabled = session.canBack) { session.pauseForManual(); browser.goBack() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(browser,power,lifecycle) {
        val release = observeMeterPage(lifecycle, { session.open(power) }, session::pausePage,
            session::resumePage, session::leave)
        onDispose { release() }
    }
    CardBrowserLayout(session,power,th,browser,onAccount,onBills,{edit=true},{confirmExit=true})
    if (edit) DormEditor(session) { edit = false }
    if (confirmExit) AlertDialog(onDismissRequest = { confirmExit = false }, title = { Text("退出一卡通？") },
        text = { Text("将清除本机一卡通会话、宿舍信息和上次余电读数。") },
        confirmButton = { TextButton({ confirmExit = false; session.logout() }) { Text("退出并清除") } },
        dismissButton = { TextButton({ confirmExit = false }) { Text("取消") } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardBrowserLayout(session: DormPower, power: Boolean, th: AppColors, browser: android.webkit.WebView,
    onAccount: (() -> Unit)?, onBills: (() -> Unit)?, edit: () -> Unit, exit: () -> Unit) {
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val keyboard = WindowInsets.isImeVisible
    val verifying = session.needsLogin || session.host != "icard.njfu.edu.cn"
    val offerLogin = session.host == "icard.njfu.edu.cn"
    fun perform(action: () -> Unit) { expanded=false; action() }
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val compact = keyboard || maxHeight < 440.dp
        Column(Modifier.fillMaxSize()) {
            if (!keyboard) {
                Row(Modifier.fillMaxWidth().padding(start=12.dp).testTag("card-toolbar"),
                    verticalAlignment=Alignment.CenterVertically) {
                    Text(session.host, Modifier.weight(1f), color=th.textSecondary, fontSize=12.sp,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    if (offerLogin) {
                        TextButton({ session.signIn(power) }) { Text("统一认证登录", maxLines=1) }
                    }
                    Box {
                        IconButton({ expanded=true }) { Icon(Icons.Default.MoreVert,"一卡通更多操作") }
                        DropdownMenu(expanded,{expanded=false}) {
                            if (!offerLogin) DropdownMenuItem({ Text("统一认证登录") },{ perform { session.signIn(power) } })
                            if (power && !session.canRemember && onAccount != null)
                                DropdownMenuItem({ Text("登录校园账号以记住宿舍") },{perform(onAccount)})
                            if (power) DropdownMenuItem({ Text("我的宿舍") },{perform(edit)})
                            if (power && onBills != null) DropdownMenuItem({ Text("缴费记录") },{perform(onBills)})
                            DropdownMenuItem({ Text("一卡通首页") },{perform { session.pauseForManual(); browser.loadUrl(ICARD_HOME) }})
                            DropdownMenuItem({ Text("浏览器打开") },{perform { visit(ctx,ICARD_HOME) }})
                            if (session.needsLogin) OfficialAccountLink()
                            DropdownMenuItem({ Text("退出一卡通") },{perform(exit)})
                        }
                    }
                }
                if (!compact) {
                    val message = when {
                        verifying -> "请在下方学校网页完成验证，可双指缩放。"
                        power && !session.canRemember -> "临时查询。可从右上角更多操作登录校园账号以记住宿舍。"
                        else -> session.status
                    }
                    if (message.isNotBlank()) Text(message,Modifier.padding(horizontal=12.dp,vertical=3.dp),
                        fontSize=13.sp,lineHeight=18.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                }
            }
            if (session.loading || session.busy && !verifying) LinearProgressIndicator(Modifier.fillMaxWidth())
            key(browser) {
                AndroidView(modifier=Modifier.fillMaxWidth().weight(1f).clipToBounds().testTag("card-web"),
                    factory={ context ->
                        FrameLayout(context).apply {
                            (browser.parent as? ViewGroup)?.removeView(browser)
                            addView(browser, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        }
                    },onRelease={ it.removeAllViews() })
            }
            if (power && !keyboard && !verifying) {
                Row(Modifier.fillMaxWidth().padding(horizontal=8.dp).testTag("card-controls"),
                    horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically) {
                    if (session.busy) TextButton(session::pauseForManual,Modifier.weight(1f)) { Text("改为手动") }
                    else TextButton({session.start(restart=true)},Modifier.weight(1f)) { Text("重新查询") }
                    Button({session.start(capture=true)},Modifier.weight(1.5f),
                        contentPadding=PaddingValues(horizontal=8.dp,vertical=6.dp)) {
                        Text(if (session.canRemember) "记住当前宿舍" else "读取本次电量")
                    }
                }
            }
        }
    }
}
