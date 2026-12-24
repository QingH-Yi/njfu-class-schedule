package com.njfu.schedule

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val amapPlaces = mapOf("ha" to "B020506B7D", "bm" to "B0H0BO4KLA", "xz" to "B001905144")
private val planPages = mapOf(
    "xz" to "https://www.njfu.edu.cn/map/",
    "bm" to "https://bmxq.njfu.edu.cn/zhfw/xqdt/index.html"
)

@Composable
private fun UniversityPlan(campus: String) {
    val assets = LocalContext.current.assets
    var loading by remember(campus) { mutableStateOf(true) }
    var bitmap by remember(campus) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(campus) {
        bitmap = withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply {
                inSampleSize = if (campus == "bm") 2 else 1
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            try {
                assets.open("maps/$campus.jpg").use { BitmapFactory.decodeStream(it, null, options) }
            } catch (_: java.io.IOException) {
                null
            }
        }
        loading = false
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxWidth().aspectRatio(1200f / 848f).clip(RoundedCornerShape(12.dp))
        .background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            Image(image.asImageBitmap(), "南林官网校园平面图", Modifier.fillMaxSize().pointerInput(Unit) {
                detectTransformGestures { center, pan, zoom, _ ->
                    val next = (scale * zoom).coerceIn(1f, 6f)
                    val focus = center - Offset(size.width / 2f, size.height / 2f)
                    val delta = focus + (offset - focus) * (next / scale) + pan
                    val x = size.width * (next - 1f) / 2
                    val y = size.height * (next - 1f) / 2
                    offset = Offset(delta.x.coerceIn(-x,x), delta.y.coerceIn(-y,y))
                    scale = next
                }
            }.graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
        } else if (loading) CircularProgressIndicator()
        else Text("无法显示地图，请查看学校原图")
    }
}

@Composable
internal fun CampusMap(th: AppColors, initial: String, schedule: Schedule, keyword: String) {
    val ctx = LocalContext.current
    var campus by remember { mutableStateOf(initial) }
    var place by remember(campus) { mutableStateOf(if (initial == campus) keyword else "") }
    val buildings = remember(schedule, campus) {
        if (campus != schedule.campus) emptyList() else schedule.courses.map {
            shortCourseLocation(it.location, true).substringBefore("\n")
        }.filter { it.isNotBlank() && it.length <= 18 && !it.all(Char::isDigit) }.distinct().take(8)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ChoiceRow(campuses, campus) { campus = it }
        val plan = planPages[campus]
        if (plan != null) key(campus) {
            UniversityPlan(campus)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("离线地图 · 双指缩放", Modifier.weight(1f), color = th.textSecondary)
                TextButton({ visit(ctx, plan) }) { Text("查看学校原图") }
            }
        } else {
            Text("淮安校区可在高德地图查看校内道路和出入口。", color = th.textSecondary)
        }
        Text("在" + campuses[campus] + "校区找地点", fontWeight = FontWeight.Bold)
        CampusField("楼名或地点", place) { place = it.take(60) }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (buildings + listOf("图书馆", "食堂", "体育馆", "校门")).distinct().forEach {
                AssistChip(onClick = { place = it }, label = { Text(it) })
            }
        }
        Text("仅将校区和输入的地点发给高德地图。留空可查看整个校区。", color = th.textSecondary)
        Button({
            val query = "南京林业大学" + campuses.getValue(campus) + "校区 " + place.trim()
            val city = if (campus == "ha") "淮安" else "南京"
            val target = if (place.isBlank()) "https://www.amap.com/place/" + amapPlaces.getValue(campus)
                else "https://uri.amap.com/search?keyword=" + Uri.encode(query.trim()) +
                    "&city=" + Uri.encode(city) + "&view=map&callnative=1"
            visit(ctx, target)
        }, Modifier.fillMaxWidth()) { Text("在高德地图查看") }
    }
}
