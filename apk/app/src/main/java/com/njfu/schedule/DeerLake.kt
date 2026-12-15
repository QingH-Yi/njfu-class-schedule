package com.njfu.schedule

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/** 插画始终等比贴在湖岸一侧。宽屏往左延展天空，避免裁掉小鹿或把树拉宽。 */
@Composable
internal fun DeerLake(th: AppColors, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val side = minOf(maxWidth, maxHeight)
        val wide = maxWidth > side
        Image(
            painterResource(if (th.dark) R.drawable.deer_night else R.drawable.deer_day),
            contentDescription = null,
            modifier = Modifier.align(Alignment.BottomEnd).size(side).drawWithCache {
                val clear = th.bg.copy(alpha = 0f)
                val sky = Brush.verticalGradient(listOf(th.bg, clear), endY = size.height * 0.36f)
                val edge = if (wide) Brush.horizontalGradient(listOf(th.bg, clear), endX = size.width * 0.36f) else null
                onDrawWithContent {
                    drawContent()
                    drawRect(sky)
                    if (edge != null) drawRect(edge)
                }
            }
        )
        if (!wide) {
            // 枝叶和光晕覆盖在天空上方，平板上两幅图相交也不会截断树枝。
            Spacer(Modifier.matchParentSize().drawWithCache {
                val sunlight = if (th.dark) Color(0xFF155664) else Color(0xFFFFEFC0)
                val glow = Brush.radialGradient(
                    listOf(sunlight.copy(alpha = 0.62f), sunlight.copy(alpha = 0f)),
                    center = Offset(size.width, 0f), radius = minOf(size.width, size.height * 0.60f)
                )
                onDrawBehind { drawRect(glow) }
            })
            Image(
                painterResource(R.drawable.deer_branch), contentDescription = null,
                alpha = if (th.dark) 0.44f else 0.60f,
                modifier = Modifier.align(Alignment.TopEnd).size(minOf(side * 0.46f, 220.dp))
            )
        }
    }
}

/** 让滚动到树影上的节次、时间和星期仍然可读。 */
internal fun Modifier.deerLabel(th: AppColors): Modifier = if (th.deer) {
    background(th.surface.copy(alpha = 0.92f), RoundedCornerShape(10.dp))
        .padding(horizontal = 6.dp, vertical = 3.dp)
} else this

/** 在卡片下角压一对浅叶纹，所有笔触都在文字下层。 */
internal fun Modifier.deerGlaze(ink: Color, dark: Boolean) = drawWithCache {
    val shine = Brush.linearGradient(
        listOf(Color.White.copy(alpha = if (dark) 0.07f else 0.4f), Color.White.copy(alpha = 0f)),
        end = Offset(size.width, size.height * 0.72f)
    )
    val radius = CornerRadius(10.dp.toPx())
    val rim = Stroke(1.25.dp.toPx())
    val w = size.width
    val h = size.height
    val s = minOf(1.dp.toPx(), w / 46f, h / 100f)
    val leaves = Path().apply {
        moveTo(w - 7 * s, h)
        cubicTo(w - 19 * s, h - s, w - 18 * s, h - 6 * s, w - 24 * s, h - 8 * s)
        cubicTo(w - 12 * s, h - 9 * s, w - 10 * s, h - 4 * s, w - 7 * s, h)
        moveTo(w - 6 * s, h)
        cubicTo(w - 9 * s, h - 12 * s, w - 2 * s, h - 13 * s, w - s, h - 22 * s)
        cubicTo(w + 4 * s, h - 10 * s, w - 3 * s, h - 3 * s, w - 6 * s, h)
    }
    onDrawBehind {
        drawRect(shine)
        drawPath(leaves, ink.copy(alpha = 0.12f))
        drawRoundRect(ink.copy(alpha = 0.16f), cornerRadius = radius, style = rim)
    }
}
