package com.njfu.schedule

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.graphics.Brush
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

enum class ThemeScene { Plain, Starry, Deer }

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
    val cardColors: List<Pair<Color, Color>>, // 课程卡片 (底色, 文字)
    val scene: ThemeScene = ThemeScene.Plain
) {
    val starry get() = scene == ThemeScene.Starry
    val deer get() = scene == ThemeScene.Deer

    // 系统按钮和自绘选中态共用前景色，浅色强调色上不能固定用白字。
    val onAccent = if (contrastRatio(accent, Color.White) >= MIN_CARD_CONTRAST) Color.White else Color.Black

    fun cardColor(name: String): Pair<Color, Color> {
        var h = 0
        for (ch in name) h = h * 31 + ch.code
        return cardColors[((h % cardColors.size) + cardColors.size) % cardColors.size]
    }
}

// 内置、全局自定义和单门课自定义使用同一条对比度规则。
private fun cardPair(
    h: Float, sat: Float, light: Float, textSat: Float, textLight: Float, textHue: Float = h
): Pair<Color, Color> {
    val bg = Color.hsl(h, sat, light)
    val step = if (light < textLight) 0.01f else -0.01f
    var l = textLight
    while (l in 0.01f..0.99f && contrastRatio(bg, Color.hsl(textHue, textSat, l)) < MIN_CARD_CONTRAST) {
        l = (l + step).coerceIn(0f, 1f)
    }
    return bg to Color.hsl(textHue, textSat, l)
}

private fun makeHslPalette(
    hues: List<Float>, sat: Float, bgLight: Float, txtLight: Float
) = hues.map { cardPair(it, sat, bgLight, sat * 0.9f, txtLight) }

/** WCAG 相对亮度对比度（1..21） */
private fun contrastRatio(a: Color, b: Color): Double {
    val la = a.luminance() + 0.05
    val lb = b.luminance() + 0.05
    return if (la > lb) la / lb else lb / la
}

/** 课程卡片文字对底色的最低对比度（正文可读线，WCAG AA = 4.5） */
private const val MIN_CARD_CONTRAST = 4.5

private fun makeDarkPalette(hues: List<Float>, sat: Float) =
    hues.map { cardPair(it, sat * 0.55f, 0.30f, sat * 0.75f, 0.80f) }

// 均匀分布 20 个色相
private val EVEN_HUES = (0..19).map { it * 18f }

/**
 * 一套完整主题：不仅有卡片色，还有配套的背景/表面/文字/强调色。
 * 早期版本背景写死成暖米色，切到冷色系时背景不跟着变，色调割裂；
 * 现在背景是主题的一部分。
 */
private data class ThemeDef(
    val name: String,
    val hues: List<Float>,
    val sat: Float,        // 卡片饱和度
    val bgLight: Float,    // 卡片亮度（浅色模式）
    val txtLight: Float,   // 卡片文字亮度
    val accent: Color,
    // 浅色模式的界面底色
    val bg: Color,
    val surface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val divider: Color,
    val scene: ThemeScene = ThemeScene.Plain
)

private val MACARON = ThemeDef(
    "马卡龙", EVEN_HUES, 0.45f, 0.88f, 0.35f, Color(0xFFE8919E),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)
private val SEA = ThemeDef(
    "海盐", EVEN_HUES.map { (it + 180f) % 360f }, 0.40f, 0.85f, 0.32f, Color(0xFF2E8FA8),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)
private val SAKURA = ThemeDef(
    "樱花", EVEN_HUES.map { (it * 0.6f + 320f) % 360f }, 0.42f, 0.88f, 0.35f, Color(0xFFB4548A),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)
private val MATCHA = ThemeDef(
    "抹茶", EVEN_HUES.map { (it * 0.4f + 70f) % 360f }, 0.38f, 0.86f, 0.32f, Color(0xFF5E8A3A),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)
private val LAVENDER = ThemeDef(
    "薰衣草", EVEN_HUES.map { (it * 0.3f + 260f) % 360f }, 0.35f, 0.87f, 0.34f, Color(0xFF7E5EA6),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)
private val CORAL = ThemeDef(
    "珊瑚", EVEN_HUES.map { (it * 0.5f + 10f) % 360f }, 0.48f, 0.87f, 0.34f, Color(0xFFD4735E),
    bg = Color(0xFFFDF8F1), surface = Color(0xFFFFF7EE),
    textPrimary = Color(0xFF5A4A40), textSecondary = Color(0xFFA08D7C), divider = Color(0xFFF0E5D8)
)

// ── v2.11 新增 4 套：风格差异明显，不是只换色相 ──
// 现有 6 套的饱和度都在 0.35~0.48、亮度都在 0.85~0.88，切换时只有细微色相变化；
// 新增的分别在饱和度、色调、背景色上做出区别，一眼能分辨。

/** 晨雾：灰调低饱和，护眼耐看——饱和度只有 0.16，和马卡龙那种"糖果色"完全不同 */
private val MIST = ThemeDef(
    "晨雾",
    listOf(210f, 220f, 200f, 190f, 230f, 240f, 180f, 215f, 205f, 225f,
           195f, 235f, 185f, 220f, 210f, 200f, 230f, 190f, 215f, 205f),
    0.16f, 0.90f, 0.36f, Color(0xFF5B7C99),
    bg = Color(0xFFF4F6F8), surface = Color(0xFFFBFCFD),
    textPrimary = Color(0xFF44505C), textSecondary = Color(0xFF8592A0), divider = Color(0xFFE3E8EC)
)

/** 奶油：暖黄高亮，柔和亲切 */
private val CREAM = ThemeDef(
    "奶油",
    listOf(40f, 48f, 35f, 52f, 44f, 30f, 56f, 42f, 38f, 50f,
           46f, 32f, 54f, 40f, 36f, 48f, 44f, 34f, 50f, 42f),
    0.42f, 0.90f, 0.34f, Color(0xFFD9A441),
    bg = Color(0xFFFFFBF2), surface = Color(0xFFFFFDF8),
    textPrimary = Color(0xFF5C4C30), textSecondary = Color(0xFFA89774), divider = Color(0xFFF2E8D5)
)

/** 薄荷：清爽绿调，透气感 */
private val MINT = ThemeDef(
    "薄荷",
    listOf(150f, 165f, 140f, 170f, 155f, 145f, 175f, 160f, 150f, 168f,
           142f, 172f, 158f, 148f, 165f, 152f, 170f, 146f, 160f, 155f),
    0.42f, 0.87f, 0.30f, Color(0xFF3FA37A),
    bg = Color(0xFFF3FAF6), surface = Color(0xFFFAFEFC),
    textPrimary = Color(0xFF3D5A4C), textSecondary = Color(0xFF7C9B8B), divider = Color(0xFFDCEBE3)
)

/** 暮色：紫蓝沉静 */
private val DUSK = ThemeDef(
    "暮色",
    listOf(255f, 270f, 240f, 285f, 260f, 245f, 290f, 265f, 250f, 275f,
           242f, 280f, 258f, 248f, 272f, 262f, 282f, 246f, 268f, 256f),
    0.38f, 0.88f, 0.33f, Color(0xFF7A63C7),
    bg = Color(0xFFF7F5FB), surface = Color(0xFFFDFCFF),
    textPrimary = Color(0xFF4A4460), textSecondary = Color(0xFF8C87A3), divider = Color(0xFFE8E4F0)
)

// 明亮的晨星与夜空共用一组色相，保留青、紫、琥珀的区别。
private val STARRY = ThemeDef(
    "星空",
    listOf(218f, 267f, 185f, 39f, 244f, 322f, 198f, 160f, 285f, 25f,
           228f, 178f, 301f, 47f, 251f, 210f, 339f, 192f, 273f, 152f),
    0.68f, 0.88f, 0.25f, Color(0xFF4156AD),
    bg = Color(0xFFEDF3FF), surface = Color(0xFFF8FAFF),
    textPrimary = Color(0xFF1B2952), textSecondary = Color(0xFF475C86), divider = Color(0xFFCDD9F2),
    scene = ThemeScene.Starry
)

// 鹿鸣：从水杉、湖水、野花和鹿毛取色，避开情侣课表的玫瑰粉。
private val DEER = ThemeDef(
    "鹿鸣",
    listOf(172f, 43f, 204f, 94f, 249f, 158f, 27f, 185f,
           216f, 77f, 151f, 38f, 194f, 23f, 48f, 266f),
    0.60f, 0.843f, 0.235f, Color(0xFF126856),
    bg = Color(0xFFECF7EF), surface = Color(0xFFF7FCF6),
    textPrimary = Color(0xFF163D36), textSecondary = Color(0xFF42655B), divider = Color(0xFFC6DED3),
    scene = ThemeScene.Deer
)

// 序号持久化在设置里，新主题只追加。
private val THEME_DEFS = listOf(MACARON, SEA, SAKURA, MATCHA, LAVENDER, CORAL, MIST, CREAM, MINT, DUSK, STARRY, DEER)

val PALETTE_NAMES = THEME_DEFS.map { it.name }

/** 浅色卡片列表，设置预览和课表直接复用。 */
val PALETTES: List<List<Pair<Color, Color>>> =
    THEME_DEFS.map { makeHslPalette(it.hues, it.sat, it.bgLight, it.txtLight) }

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
    return if (dark) cardPair(h, 0.35f, 0.30f, 0.55f, 0.82f)
    else cardPair(h, 0.50f, 0.86f, 0.50f, 0.33f)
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
        cardPair(h, 0.52f, 0.84f, 0.5f, 0.33f)
    }

fun appColors(dark: Boolean, paletteId: Int, customHue: Int): AppColors {
    val useCustom = customHue in 0..359
    val idx = paletteId.coerceIn(0, THEME_DEFS.lastIndex)
    val def = THEME_DEFS[idx]
    val scene = if (useCustom) ThemeScene.Plain else def.scene
    if (scene == ThemeScene.Deer && dark) {
        val jade = Color(0xFF8DE4C5)
        return AppColors(
            dark = true, scene = scene,
            bg = Color(0xFF092533), surface = Color(0xFF10323E),
            textPrimary = Color(0xFFEBFBF3), textSecondary = Color(0xFFA5CCC9),
            divider = Color(0xFF29505B), accent = jade,
            todayTint = jade.copy(alpha = 0.09f),
            cardColors = def.hues.map { hue ->
                // 夜间将暖黄底偏向琥珀，黄绿底偏向松绿，文字保留原本的花叶色。
                val base = when {
                    hue < 60f -> hue - 15f
                    hue < 120f -> hue + 43f
                    else -> hue
                }
                cardPair(base, 0.48f, 0.235f, 0.88f, 0.87f, textHue = hue)
            }
        )
    }
    if (scene == ThemeScene.Starry && dark) {
        val moonlight = Color(0xFFA7DBFF)
        return AppColors(
            dark = true, scene = scene,
            bg = Color(0xFF0B1330), surface = Color(0xFF172344),
            textPrimary = Color(0xFFEEF4FF), textSecondary = Color(0xFFB7C8EC),
            divider = Color(0xFF30436C), accent = moonlight,
            todayTint = moonlight.copy(alpha = 0.11f),
            cardColors = def.hues.map { cardPair(it, 0.45f, 0.28f, 0.78f, 0.91f) }
        )
    }
    val accent = if (useCustom) Color.hsl(customHue.toFloat(), 0.55f, 0.5f) else def.accent
    // 卡片色：自定义色相走调色板；否则按主题生成，深色模式单独压暗
    // （v2.11 之前深色也直接用浅色那套，卡片发白刺眼）
    val cardColors = when {
        useCustom && dark -> (0..9).map { i ->
            val h = (customHue.toFloat() + i * 20) % 360f
            cardPair(h, 0.35f, 0.30f, 0.55f, 0.80f)
        }
        useCustom -> paletteFromHue(customHue.toFloat())
        dark -> makeDarkPalette(def.hues, def.sat)
        else -> PALETTES[idx]
    }
    return if (dark) {
        // 深色背景带一点主题色调（按强调色的色相压到很暗），否则所有主题深色模式都是同一个暖棕
        val h = accentToHue(accent)
        AppColors(
            dark = true,
            bg = Color.hsl(h, 0.10f, 0.11f),
            surface = Color.hsl(h, 0.10f, 0.16f),
            textPrimary = Color.hsl(h, 0.20f, 0.92f),
            textSecondary = Color.hsl(h, 0.12f, 0.68f),
            divider = Color.hsl(h, 0.10f, 0.22f),
            accent = accent,
            todayTint = accent.copy(alpha = 0.16f), cardColors = cardColors
        )
    } else {
        // 自定义色相独立于上次选择的主题，避免切走星空后仍残留蓝色底。
        val base = if (useCustom) MACARON else def
        AppColors(
            dark = false, scene = scene,
            bg = base.bg, surface = base.surface,
            textPrimary = base.textPrimary, textSecondary = base.textSecondary,
            divider = base.divider, accent = accent,
            todayTint = accent.copy(alpha = 0.13f), cardColors = cardColors
        )
    }
}

/** 取强调色的色相（度），用于给深色背景/文字带上主题色调 */
private fun accentToHue(c: Color): Float {
    val r = c.red; val g = c.green; val b = c.blue
    val max = maxOf(r, g, b); val min = minOf(r, g, b)
    if (max == min) return 30f   // 灰阶兜底给暖色
    val d = max - min
    return when (max) {
        r -> (60f * ((g - b) / d) + 360f) % 360f
        g -> 60f * ((b - r) / d) + 120f
        else -> 60f * ((r - g) / d) + 240f
    }
}

/** 当前应使用的配色（设置项 + 系统深色状态 → AppColors） */
fun currentAppColors(context: android.content.Context): AppColors {
    val sysDark = (context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    return appColors(resolveDark(Repository.themeMode, Repository.invert, sysDark),
        Repository.paletteId, Repository.customHue)
}

fun resolveDark(mode: String, invert: Boolean, systemDark: Boolean): Boolean {
    val dark = when (mode) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    return dark xor invert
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
    val progress = remember { Animatable(0f) }
    var exiting by remember { mutableStateOf(false) }
    // 键盘是否弹起：弹起时返回键应该先收键盘，而不是把整个弹窗关掉（会丢输入）
    val imeVisible = WindowInsets.isImeVisible
    val imeController = LocalSoftwareKeyboardController.current
    BackHandler(enabled = imeVisible) {
        imeController?.hide()
    }
    val close = { exiting = true }
    // 退出动画结束就移除窗口，避免固定延时期间拦住下一次点击。
    LaunchedEffect(exiting) {
        if (exiting) {
            progress.animateTo(0f, tween(150))
            onDismissRequest()
        } else {
            progress.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow))
        }
    }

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
                    scaleX = 0.90f + 0.10f * progress.value
                    scaleY = 0.86f + 0.14f * progress.value
                    alpha = progress.value
                }
            ) {
                Column(
                    Modifier
                        .padding(horizontal = 20.dp, vertical = 18.dp)
                        .graphicsLayer {
                            // 内容随弹窗展开淡入 + 轻微上移，进场更有层次（有限时长，不阻塞测试 idle）
                            alpha = ((progress.value - 0.45f) / 0.55f).coerceIn(0f, 1f)
                            translationY = (1f - progress.value) * 18f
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
        visualTransformation = if (keyboardType == androidx.compose.ui.text.input.KeyboardType.Password)
            PasswordVisualTransformation() else VisualTransformation.None,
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
 * 分段选择器：一排等宽选项，选中项用强调色实底和高对比度文字。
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
                        .selectable(selected = on, role = Role.RadioButton) { onSelect(i) }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        fontSize = 12.5.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) th.onAccent else th.textPrimary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/** 顶栏、空课表和色系设置共用同一枚图标。 */
@Composable
internal fun ThemeMark(th: AppColors, modifier: Modifier) {
    when (th.scene) {
        ThemeScene.Deer -> Image(painterResource(R.drawable.deer_mark), contentDescription = null, modifier = modifier)
        ThemeScene.Starry -> MoonMark(th, modifier)
        ThemeScene.Plain -> Unit
    }
}

/** 今日高亮在湖面前渐隐。 */
internal fun AppColors.todayColumn(): Modifier = if (deer) {
    Modifier.background(Brush.verticalGradient(
        0f to todayTint, 0.55f to todayTint.copy(alpha = 0.08f), 0.88f to todayTint.copy(alpha = 0f)
    ))
} else Modifier.background(todayTint)

/** 按可用宽度分列，缩略图使用当前明暗模式下的真实背景和课程色。 */
@Composable
fun PaletteSwatchRow(
    th: AppColors,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onCustom: () -> Unit
) {
    val previews = remember(th.dark) { PALETTE_NAMES.indices.map { appColors(th.dark, it, -1) } }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp)) {
        val columns = when {
            maxWidth < 184.dp -> 2
            maxWidth < 248.dp -> 3
            else -> 4
        }
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PALETTE_NAMES.indices.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { index ->
                        val selected = index == selectedIndex
                        val preview = previews[index]
                        val shape = RoundedCornerShape(10.dp)
                        Column(
                            Modifier.weight(1f).clip(shape)
                                .selectable(selected = selected, role = Role.RadioButton) { onSelect(index) }
                                .padding(horizontal = 3.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                Modifier.fillMaxWidth().height(34.dp).clip(shape)
                                    .background(preview.bg)
                                    .border(if (selected) 2.dp else 1.dp, if (selected) th.accent else th.divider, shape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (preview.scene != ThemeScene.Plain) {
                                    ThemeMark(preview, Modifier.size(26.dp))
                                } else {
                                    Row(
                                        Modifier.fillMaxWidth(0.74f),
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        for (k in listOf(0, 3, 6)) {
                                            val (bg, text) = preview.cardColors[k]
                                            Spacer(
                                                Modifier.weight(1f).height(if (k == 3) 21.dp else 14.dp)
                                                    .clip(RoundedCornerShape(3.dp)).background(bg)
                                                    .border(1.dp, text.copy(alpha = 0.18f), RoundedCornerShape(3.dp))
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(
                                PALETTE_NAMES[index],
                                fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1,
                                color = if (selected) th.textPrimary else th.textSecondary,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            val custom = selectedIndex == -1
            val shape = RoundedCornerShape(10.dp)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 3.dp).clip(shape)
                    .background(th.surface)
                    .border(if (custom) 2.dp else 1.dp, if (custom) th.accent else th.divider, shape)
                    .selectable(selected = custom, role = Role.RadioButton, onClick = onCustom)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("自定义", fontSize = 12.sp, lineHeight = 16.sp, color = th.textPrimary,
                    fontWeight = if (custom) FontWeight.Bold else FontWeight.Normal)
                Spacer(Modifier.width(12.dp))
                val rainbow = remember { Brush.horizontalGradient((0..360 step 60).map { Color.hsl(it.toFloat(), 0.68f, 0.70f) }) }
                Spacer(Modifier.weight(1f).height(8.dp).background(rainbow, RoundedCornerShape(4.dp)))
            }
        }
    }
}

