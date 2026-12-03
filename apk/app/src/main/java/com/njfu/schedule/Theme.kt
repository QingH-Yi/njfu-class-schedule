package com.njfu.schedule

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

/**
 * 应用配色：奶油底 + 马卡龙系卡片，支持深色/反色/多色系/自定义色相。
 * 全部颜色集中在这里，界面组件只认 AppColors。
 */
data class AppColors(
    val dark: Boolean,
    val bg: Color,          // 页面背景
    val surface: Color,     // 顶栏/弹窗
    val textPrimary: Color,
    val textSecondary: Color,
    val divider: Color,
    val accent: Color,      // 强调色（胶囊/滑块/高亮）
    val todayTint: Color,   // 今天那一列的底色
    val cardColors: List<Pair<Color, Color>> // 课程卡片 (底色, 文字)
) {
    fun cardColor(name: String): Pair<Color, Color> {
        var h = 0
        for (ch in name) h = h * 31 + ch.code
        return cardColors[((h % cardColors.size) + cardColors.size) % cardColors.size]
    }
}

// 色系定义：每套 20 色（底色, 深文字），程序化生成确保不重不漏
// paletteHues: 色相列表；sat/lightness 控制色调风格
private fun makeHslPalette(
    hues: List<Float>, sat: Float, bgLight: Float, txtLight: Float
): List<Pair<Color, Color>> = hues.map { h ->
    Color.hsl(h, sat, bgLight) to Color.hsl(h, sat * 0.9f, txtLight)
}

// 均匀分布 20 个色相
private val EVEN_HUES = (0..19).map { it * 18f }

private val MACARON = makeHslPalette(EVEN_HUES, 0.45f, 0.88f, 0.35f)
private val SEA = makeHslPalette(EVEN_HUES.map { (it + 180f) % 360f }, 0.40f, 0.85f, 0.32f)
private val SAKURA = makeHslPalette(EVEN_HUES.map { (it * 0.6f + 320f) % 360f }, 0.42f, 0.88f, 0.35f)
private val MATCHA = makeHslPalette(EVEN_HUES.map { (it * 0.4f + 70f) % 360f }, 0.38f, 0.86f, 0.32f)
private val LAVENDER = makeHslPalette(EVEN_HUES.map { (it * 0.3f + 260f) % 360f }, 0.35f, 0.87f, 0.34f)
private val CORAL = makeHslPalette(EVEN_HUES.map { (it * 0.5f + 10f) % 360f }, 0.48f, 0.87f, 0.34f)

val PALETTE_NAMES = listOf("马卡龙", "海盐", "樱花", "抹茶", "薰衣草", "珊瑚")
val PALETTES = listOf(MACARON, SEA, SAKURA, MATCHA, LAVENDER, CORAL)
private val PALETTE_ACCENTS = listOf(
    Color(0xFFE8919E), Color(0xFF2E8FA8), Color(0xFFB4548A), Color(0xFF5E8A3A),
    Color(0xFF7E5EA6), Color(0xFFD4735E)
)

val COURSE_COLOR_HUES = listOf(
    0f,     // 红
    18f,    // 砖红
    36f,    // 橙
    55f,    // 黄
    75f,    // 黄绿
    95f,    // 绿
    120f,   // 深绿
    150f,   // 薄荷
    170f,   // 青
    190f,   // 天蓝
    210f,   // 蓝
    230f,   // 深蓝
    255f,   // 靛蓝
    275f,   // 紫
    295f,   // 深紫
    315f,   // 粉紫
    335f,   // 桃粉
    350f,   // 粉红
    10f,    // 珊瑚
    -1f     // 跟随色系（重置）
)

/** 由色相生成课程卡片颜色（底色, 深文字）——用于课程自定义颜色 */
fun cardColorFromHue(hue: Float, dark: Boolean): Pair<Color, Color> {
    val h = ((hue % 360) + 360) % 360
    return if (dark) Color.hsl(h, 0.35f, 0.32f) to Color.hsl(h, 0.55f, 0.82f)
    else Color.hsl(h, 0.50f, 0.86f) to Color.hsl(h, 0.50f, 0.33f)
}

/** 情侣课表标识色：TA 的课统一用玫瑰色，和我的自动配色一眼区分 */
val PARTNER_TINT = Color(0xFFE86A8E)

/** TA 的课程卡片配色（底色, 文字）：浅色模式淡玫瑰、深色模式深玫瑰，保证文字对比度 */
fun partnerCardColors(dark: Boolean): Pair<Color, Color> =
    if (dark) Color(0xFF4A2A34) to Color(0xFFFFD6E0)
    else Color(0xFFFFDCE5) to Color(0xFF8A3550)

/** 由色相生成一套自定义的柔和配色（自定义颜色用） */
fun paletteFromHue(hue: Float): List<Pair<Color, Color>> =
    (0..9).map { i ->
        val h = (hue + i * 20) % 360f
        Color.hsl(h, 0.52f, 0.84f) to Color.hsl(h, 0.5f, 0.33f)
    }

fun appColors(dark: Boolean, paletteId: Int, customHue: Int): AppColors {
    val useCustom = customHue in 0..359
    val idx = paletteId.coerceIn(0, PALETTES.lastIndex)
    val cardColors = if (useCustom) paletteFromHue(customHue.toFloat()) else PALETTES[idx]
    val accent = if (useCustom) Color.hsl(customHue.toFloat(), 0.55f, 0.5f) else PALETTE_ACCENTS[idx]
    return if (dark) {
        AppColors(
            dark = true,
            bg = Color(0xFF211D19), surface = Color(0xFF2C2721),
            textPrimary = Color(0xFFEFE6DB), textSecondary = Color(0xFFB3A493),
            divider = Color(0xFF3B342C), accent = accent,
            todayTint = accent.copy(alpha = 0.16f), cardColors = cardColors
        )
    } else {
        AppColors(
            dark = false,
            bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
            textPrimary = Color(0xFF6B584C), textSecondary = Color(0xFFA08D7C),
            divider = Color(0xFFF0E5D8), accent = accent,
            todayTint = accent.copy(alpha = 0.13f), cardColors = cardColors
        )
    }
}

/** 当前应使用的配色（设置项 + 系统深色状态 → AppColors） */
fun currentAppColors(context: android.content.Context): AppColors {
    val sysDark = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    val base = when (Repository.themeMode) {
        "light" -> false
        "dark" -> true
        else -> sysDark
    }
    return appColors(if (Repository.invert) !base else base, Repository.paletteId, Repository.customHue)
}

/**
 * 带缩放+淡入淡出动画的弹窗：圆角大卡片风格。
 * 进入用 spring（轻微回弹，收尾自然），退出用 tween 快速收走；
 * 纵向比横向略微"拉伸"一点（scaleY 略大于 scaleX），像被轻轻撑开，比等比缩放更有手感。
 * content 里的按钮调用 close() 触发退出动画后再真正关闭。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MacDialog(
    color: Color,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit
) {
    var visible by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    // 键盘是否弹起：弹起时返回键应该先收键盘，而不是把整个弹窗关掉（会丢输入）
    val imeVisible = WindowInsets.isImeVisible
    val imeController = LocalSoftwareKeyboardController.current
    BackHandler(enabled = imeVisible) {
        imeController?.hide()
    }
    LaunchedEffect(Unit) { visible = true }
    if (exiting) {
        LaunchedEffect(Unit) {
            delay(200)
            onDismissRequest()
        }
    }
    val close = { if (!exiting) { exiting = true; visible = false } }

    // 0=收起 1=展开；进入走 spring（带回弹），退出走 tween
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (visible)
            spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow)
        else
            tween(durationMillis = 150),
        label = "dialogProgress"
    )

    Dialog(
        onDismissRequest = { close() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 22.dp), contentAlignment = Alignment.Center) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = color,
                shadowElevation = 8.dp,
                modifier = Modifier.graphicsLayer {
                    // 进入时纵向先"撑开"再回落（scaleY 略大于 scaleX），退出时同步收拢
                    scaleX = 0.90f + 0.10f * progress
                    scaleY = 0.86f + 0.14f * progress
                    alpha = progress
                }
            ) {
                Column(
                    Modifier
                        .padding(horizontal = 20.dp, vertical = 18.dp)
                        .graphicsLayer {
                            // 内容随弹窗展开淡入 + 轻微上移，进场更有层次（有限时长，不阻塞测试 idle）
                            alpha = ((progress - 0.45f) / 0.55f).coerceIn(0f, 1f)
                            translationY = (1f - progress) * 18f
                        }
                ) {
                    content(close)
                }
            }
        }
    }
}

/* ───────────────────────── 设置界面统一组件 ─────────────────────────
 * 目标：整齐、规律、精致——所有设置项都用同一套「图标 + 标题(+副标题) + 右侧控件」
 * 的行式排版，行高/间距/圆角/分隔线全部一致；分组用圆角卡片归拢。
 */

/** 设置图标的柔和配色（与马卡龙主题协调），按分组取用，让界面更有层次 */
val SETTING_TINTS = listOf(
    Color(0xFF7C9BE8), // 蓝
    Color(0xFFE88AA5), // 粉
    Color(0xFF6FBF9B), // 绿
    Color(0xFFE0A55C), // 橙
    Color(0xFF9B86D9), // 紫
    Color(0xFF57B6C4)  // 青
)

/** 删除等危险操作的红色（深浅色各取一档，保证在明暗两种卡片上都看得清） */
fun dangerRed(th: AppColors): Color = if (th.dark) Color(0xFFEF5350) else Color(0xFFD63A2F)

/** 设置分组标题：强调色小竖条 + 图标 + 标题，统一节奏（比纯文字更有层次） */
@Composable
fun SectionTitle(text: String, color: Color, icon: String = "") {
    Row(
        modifier = Modifier.padding(top = 18.dp, bottom = 8.dp).padding(start = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(14.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(color)
        )
        Spacer(Modifier.width(7.dp))
        if (icon.isNotEmpty()) {
            Text(icon, fontSize = 13.sp)
            Spacer(Modifier.width(5.dp))
        }
        Text(text, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = color)
    }
}

/** 设置分组卡片：圆角浅底 + 细边框，把一组行归拢成块（不再平铺） */
@Composable
fun SettingsCard(th: AppColors, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = th.bg.copy(alpha = if (th.dark) 0.55f else 0.65f),
        border = BorderStroke(1.dp, th.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

/** 设置行：左侧彩色圆角图标 + 标题(+副标题)，右侧放控件/箭头。整行可点（onClick 非空时）。 */
@Composable
fun SettingsRow(
    th: AppColors,
    icon: String,
    iconColor: Color,
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    val base = Modifier.fillMaxWidth()
    val row = if (onClick != null) base.clickable { onClick() } else base
    Row(
        modifier = row.padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(iconColor.copy(alpha = if (th.dark) 0.26f else 0.18f)),
            contentAlignment = Alignment.Center
        ) { Text(icon, fontSize = 15.sp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = th.textPrimary)
            if (!subtitle.isNullOrEmpty()) {
                Spacer(Modifier.height(1.dp))
                Text(subtitle, fontSize = 11.sp, lineHeight = 15.sp, color = th.textSecondary)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(10.dp))
            trailing()
        }
    }
}

/** 分组内的细分隔线：左侧让出图标位，视觉更整齐（最后一行后不画，由调用方控制） */
@Composable
fun SettingsDivider(th: AppColors) {
    HorizontalDivider(
        color = th.divider,
        thickness = 1.dp,
        modifier = Modifier.padding(start = 58.dp, end = 14.dp)
    )
}

/** 开关行：图标 + 标题(+副标题) + 右侧 Switch（整行可点切换） */
@Composable
fun SettingsSwitchRow(
    th: AppColors,
    icon: String,
    iconColor: Color,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null
) {
    SettingsRow(th, icon, iconColor, title, subtitle, onClick = { onCheckedChange(!checked) }) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = iconColor)
        )
    }
}

/** 右侧值 + 箭头（表示"点进去还能改"） */
@Composable
fun SettingsChevron(th: AppColors) {
    Text("›", fontSize = 18.sp, color = th.textSecondary.copy(alpha = 0.7f))
}

/** 设置里的输入框：左侧图标 + 统一圆角/边框，与设置行同宽同边距，整体更整齐 */
@Composable
fun SettingField(
    th: AppColors,
    icon: String,
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    padded: Boolean = true,
    keyboardType: androidx.compose.ui.text.input.KeyboardType =
        androidx.compose.ui.text.input.KeyboardType.Text
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        leadingIcon = { Text(icon, fontSize = 15.sp) },
        singleLine = singleLine,
        shape = RoundedCornerShape(12.dp),
        textStyle = androidx.compose.material3.LocalTextStyle.current.copy(
            fontSize = 14.sp, color = th.textPrimary
        ),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = keyboardType),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = th.accent,
            unfocusedBorderColor = th.divider,
            focusedLabelColor = th.accent,
            unfocusedLabelColor = th.textSecondary,
            cursorColor = th.accent
        ),
        modifier = modifier
            .fillMaxWidth()
            .then(if (padded) Modifier.padding(horizontal = 14.dp, vertical = 6.dp) else Modifier)
    )
}

/** 弹窗标题：可选图标 + 标题，统一各弹窗的顶部排版 */
@Composable
fun DialogHeader(th: AppColors, title: String, icon: String = "") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon.isNotEmpty()) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(th.accent.copy(alpha = if (th.dark) 0.26f else 0.16f)),
                contentAlignment = Alignment.Center
            ) { Text(icon, fontSize = 15.sp) }
            Spacer(Modifier.width(10.dp))
        }
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = th.textPrimary)
    }
}

/**
 * 分段选择器：一排等宽选项，选中项用强调色实底 + 白字。
 * 比一排 FilterChip 更整齐、更像现代 App 的设置项（选项少、互斥时用）。
 */
@Composable
fun SegmentedControl(
    th: AppColors,
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = th.divider.copy(alpha = if (th.dark) 0.5f else 0.6f),
        modifier = modifier
    ) {
        Row(Modifier.padding(3.dp)) {
            options.forEachIndexed { i, label ->
                val on = i == selectedIndex
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (on) th.accent else Color.Transparent)
                        .clickable { onSelect(i) }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        fontSize = 12.5.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) Color.White else th.textPrimary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * 色系选择行：每个色系画成一组小圆点（用该色系的卡片底色），选中的描一圈强调色。
 * 比文字 chip 更直观，也更精致。
 */@Composable
fun PaletteSwatchRow(
    th: AppColors,
    palettes: List<List<Pair<Color, Color>>>,
    names: List<String>,
    selectedIndex: Int,       // -1 = 自定义
    onSelect: (Int) -> Unit,
    onCustom: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        palettes.forEachIndexed { i, pal ->
            val on = selectedIndex == i
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .clickable { onSelect(i) }
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(Modifier.clip(RoundedCornerShape(20.dp)).padding(2.dp)) {
                    listOf(0, 2, 4).forEach { k ->
                        Box(
                            Modifier
                                .size(11.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(pal[k % pal.size].first)
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    names[i], fontSize = 10.5.sp, maxLines = 1,
                    color = if (on) th.accent else th.textSecondary,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
        // 自定义：一个彩虹渐变似的圆点
        val on = selectedIndex == -1
        Column(
            Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .clickable { onCustom() }
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier.size(35.dp).clip(RoundedCornerShape(20.dp)),
                contentAlignment = Alignment.Center
            ) {
                Row {
                    listOf(0f, 60f, 120f, 180f, 240f, 300f).forEach { h ->
                        Box(
                            Modifier.size(6.dp).background(Color.hsl(h, 0.6f, 0.7f))
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "自定义", fontSize = 10.5.sp, maxLines = 1,
                color = if (on) th.accent else th.textSecondary,
                fontWeight = if (on) FontWeight.Bold else FontWeight.Normal
            )
        }
    }
}

