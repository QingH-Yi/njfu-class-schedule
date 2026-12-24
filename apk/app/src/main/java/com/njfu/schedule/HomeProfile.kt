package com.njfu.schedule

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HomeProfile(ctx: Context,private val owner: String) {
    private val key = "home-profile:$owner"
    private val data = runCatching { JsonParser.parseString(CampusVault.load(ctx,key) ?: "{}").asJsonObject }.getOrNull()
    var name by mutableStateOf(data?.get("name")?.asString.orEmpty())
    var major by mutableStateOf(data?.get("major")?.asString.orEmpty())
    var avatar by mutableStateOf(data?.get("avatar")?.asString.orEmpty())
    fun save(ctx: Context, newName: String, newMajor: String, newAvatar: String): Boolean {
        val saved = CampusVault.trySave(ctx,key,JsonObject().apply {
            addProperty("name",newName); addProperty("major",newMajor); addProperty("avatar",newAvatar)
        }.toString())
        if (saved) {
            name = newName
            major = newMajor
            avatar = newAvatar
        }
        return saved
    }
}

@Composable
internal fun rememberHomeProfile(): HomeProfile {
    val ctx = LocalContext.current
    val owner = Repository.user
    return remember(owner) { HomeProfile(ctx,owner) }
}

@Composable
private fun ProfilePicture(picture: Bitmap?, th: AppColors, preview: Boolean = false) {
    val icon = Modifier.size(if (preview) 76.dp else 46.dp)
        .clip(RoundedCornerShape(15.dp)).background(th.cardColors[0].first)
    val label = if (preview) "头像预览" else "个人头像"
    if (picture != null) Image(picture.asImageBitmap(),label,icon,contentScale=ContentScale.Crop)
    else Image(painterResource(R.mipmap.ic_launcher_foreground),label,icon,contentScale=ContentScale.Crop)
}

@Composable
internal fun ProfileRow(profile: HomeProfile, th: AppColors, schedule: Schedule, onOpen:(String)->Unit) = key(profile) {
    val ctx = LocalContext.current
    var edit by remember { mutableStateOf(false) }
    var picture by remember { mutableStateOf<Bitmap?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(profile) {
        val original = profile.avatar
        if (original.isEmpty()) return@LaunchedEffect
        val (encoded, decoded) = withContext(Dispatchers.IO) {
            val value = if (original.startsWith("content:"))
                HomeAvatar.importImage(ctx.contentResolver,Uri.parse(original)) else original
            value to value?.let(HomeAvatar::decode)
        }
        if (profile.avatar == original) {
            picture = decoded
            unavailable = decoded == null
            if (encoded != null && decoded != null && original != encoded)
                profile.save(ctx,profile.name,profile.major,encoded)
        }
    }
    Row(Modifier.fillMaxWidth().clickable { edit = true }.padding(bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ProfilePicture(picture,th)
        Column(Modifier.weight(1f)) {
            Text(profile.name.ifBlank { "南林同学" },fontWeight=FontWeight.Bold,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(listOf((campuses[schedule.campus] ?: "新庄")+"校区", profile.major.ifBlank { "编辑个人资料" })
                .joinToString(" · "),color=th.textSecondary,fontSize=12.sp,lineHeight=18.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            if (unavailable) Text("原头像无法读取，点此重新选择",fontSize=12.sp,color=th.accent)
        }
        IconButton({onOpen("chat")},Modifier.size(38.dp)) {
            Icon(painterResource(R.drawable.ic_campus),"南林助手",tint=th.accent)
        }
        Icon(Icons.Default.ChevronRight,"编辑个人资料",tint=th.textSecondary,modifier=Modifier.size(19.dp))
    }
    if (edit) {
        var draft by remember { mutableStateOf(profile.name) }
        var major by remember { mutableStateOf(profile.major) }
        var pending by remember { mutableStateOf<String?>(null) }
        var preview by remember { mutableStateOf<Bitmap?>(null) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val avatar = pending ?: profile.avatar
        val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                error = ""
                loading = true
                scope.launch {
                    val (encoded, bitmap) = withContext(Dispatchers.IO) {
                        val value = HomeAvatar.importImage(ctx.contentResolver,uri)
                        value to value?.let(HomeAvatar::decode)
                    }
                    if (bitmap == null) error = "图片无法读取，已保留原头像。请换一张图片。"
                    else {
                        pending = encoded
                        preview = bitmap
                    }
                    loading = false
                }
            }
        }
        AlertDialog(onDismissRequest = { edit=false },title={Text("个人资料")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    ProfilePicture(if (pending == null) picture else preview, th, preview=true)
                    Column {
                        TextButton({ choose.launch(arrayOf("image/*")) }, enabled=!loading) {
                            Text(if(avatar.isEmpty()) "选择头像" else "更换头像")
                        }
                        if(avatar.isNotEmpty()) TextButton({
                            pending=""; preview=null; error=""
                        }, enabled=!loading) { Text("恢复默认") }
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
                CampusField("昵称",draft) { draft=it.take(18) }
                CampusField("学院或班级",major) { major=it.take(42) }
            }
        },confirmButton={TextButton({
            if (profile.save(ctx,draft.trim(),major.trim(),pending ?: profile.avatar)) {
                if (pending != null) { picture=preview; unavailable=false }
                edit=false
            } else error = "无法保存个人资料，请检查设备加密存储后重试。"
        },enabled=!loading) { Text("保存") }},dismissButton={TextButton({edit=false}) { Text("取消") }})
    }
}
