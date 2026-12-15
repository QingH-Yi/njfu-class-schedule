package com.njfu.schedule

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/** 背景固定在课表下方。把星点和星座的坐标缓存在绘制层，翻周和滚动时不重新排布。 */
@Composable
internal fun StarrySky(dark: Boolean, modifier: Modifier = Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width
        val h = size.height
        val sky = Brush.verticalGradient(
            if (dark) listOf(Color(0xFF14254A), Color(0xFF0B1330), Color(0xFF171B40))
            else listOf(Color(0xFFE1EDFF), Color(0xFFF2F6FF), Color(0xFFE6E7FF))
        )
        val haze = Brush.radialGradient(
            if (dark) listOf(Color(0x454E5CBD), Color.Transparent)
            else listOf(Color(0x3EACB2FC), Color.Transparent),
            center = Offset(w * 0.88f, h * 0.35f), radius = size.minDimension * 0.85f
        )
        val ink = if (dark) Color(0xFFC4E6FF) else Color(0xFF5169C0)
        val gold = if (dark) Color(0xFFFFDF92) else Color(0xFFB9792A)
        val random = Random(1902)
        val count = (w * h / (density * density * 1650f)).toInt().coerceIn(6, 420)
        val stars = List(count) { Offset(random.nextFloat() * w, random.nextFloat() * h) }
        val span = minOf(w * 0.42f, h * 0.46f, 216.dp.toPx())
        val origin = Offset(w * 0.94f - span, h * 0.24f)
        // 北斗的斗柄朝左，最后一条线闭合斗口。横竖屏下保持星座比例。
        val dipper = listOf(
            Offset(0f, 0.31f), Offset(0.18f, 0.16f), Offset(0.32f, 0.18f),
            Offset(0.52f, 0.25f), Offset(0.68f, 0.45f), Offset(0.93f, 0.41f), Offset(1f, 0.13f)
        ).map { origin + it * span }
        val lines = Path().apply {
            moveTo(dipper.first().x, dipper.first().y)
            dipper.drop(1).forEach { lineTo(it.x, it.y) }
            lineTo(dipper[3].x, dipper[3].y)
        }
        onDrawBehind {
            drawRect(sky)
            drawRect(haze)
            stars.forEachIndexed { i, p ->
                val color = if (i % 11 == 0) gold else ink
                if (i % 19 == 0) sparkle(p, 3.1.dp.toPx(), color.copy(alpha = 0.72f))
                else drawCircle(color.copy(alpha = 0.26f + i % 4 * 0.09f), (0.45f + i % 3 * 0.18f).dp.toPx(), p)
            }
            drawPath(lines, ink.copy(alpha = 0.28f), style = androidx.compose.ui.graphics.drawscope.Stroke(0.8.dp.toPx()))
            dipper.forEachIndexed { i, p ->
                val color = if (i == 6) gold else ink
                drawCircle(color.copy(alpha = 0.12f), 4.dp.toPx(), p)
                drawCircle(color.copy(alpha = 0.85f), 1.45.dp.toPx(), p)
                if (i == 0 || i == 6) sparkle(p, 4.5.dp.toPx(), color)
            }
        }
    })
}

/** 顶栏、空课表和主题缩略图共用同一枚月牙。 */
@Composable
internal fun MoonMark(th: AppColors, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val d = size.minDimension
        val center = Offset(size.width / 2f, size.height / 2f)
        val disc = Path().apply { addOval(Rect(center, d * 0.42f)) }
        val shade = Path().apply { addOval(Rect(center + Offset(d * 0.16f, -d * 0.14f), d * 0.37f)) }
        val crescent = Path.combine(PathOperation.Difference, disc, shade)
        val moon = if (th.dark) Color(0xFFFFDF92) else th.accent
        onDrawBehind {
            drawPath(crescent, moon)
            sparkle(center + Offset(0.20f * d, -0.16f * d), d * 0.15f, moon)
            sparkle(center + Offset(0.37f * d, 0.03f * d), d * 0.06f, th.textSecondary)
        }
    })
}

private fun DrawScope.sparkle(p: Offset, r: Float, color: Color) {
    val beam = Offset(r * 0.72f, 0f)
    val axis = Offset(0f, r)
    drawLine(color, p - beam, p + beam, r * 0.22f)
    drawLine(color, p - axis, p + axis, r * 0.22f)
    drawCircle(color, r * 0.24f, p)
}
