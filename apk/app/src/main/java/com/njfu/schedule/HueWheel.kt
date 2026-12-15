package com.njfu.schedule

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun HueWheel(
    hue: Int,
    label: String,
    defaultColor: Color,
    colorForHue: (Int) -> Color,
    onHueChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var previewHue by remember { mutableIntStateOf(-1) }
    val commitHue by rememberUpdatedState(onHueChange)
    Box(
        modifier.size(116.dp)
            .semantics {
                contentDescription = label
                stateDescription = if (hue < 0) "默认配色" else "${hue}°"
                progressBarRangeInfo = ProgressBarRangeInfo(hue.coerceAtLeast(0).toFloat(), 0f..359f)
                setProgress {
                    commitHue(it.roundToInt().coerceIn(0, 359))
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val halfSize = min(size.width, size.height) / 2f
                    val distance = (down.position - center).getDistance()
                    if (distance !in (halfSize - 28.dp.toPx())..halfSize) return@awaitEachGesture

                    down.consume()
                    previewHue = hueAt(down.position - center)
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                ?: break
                            if (change.isConsumed) break
                            if (!change.pressed) {
                                change.consume()
                                commitHue(previewHue)
                                break
                            }
                            val offset = change.position - center
                            if (offset.getDistance() > 6.dp.toPx()) previewHue = hueAt(offset)
                            change.consume()
                        }
                    } finally {
                        previewHue = -1
                    }
                }
            }
            .drawWithCache {
                val trackWidth = 16.dp.toPx()
                val radius = size.minDimension / 2f - 11.dp.toPx()
                val brush = Brush.sweepGradient(
                    (0..360 step 30).map { Color.hsl(it.toFloat(), 0.72f, 0.57f) }
                )
                onDrawBehind {
                    drawCircle(brush, radius = radius, style = Stroke(trackWidth))
                    val selected = if (previewHue >= 0) previewHue else hue
                    val fill = if (selected >= 0) colorForHue(selected) else defaultColor
                    drawCircle(fill, radius = radius - 15.dp.toPx())
                    drawCircle(Color.Black.copy(alpha = 0.14f), radius = radius - 15.dp.toPx(),
                        style = Stroke(1.dp.toPx()))
                    if (selected >= 0) {
                        val radians = Math.toRadians(selected.toDouble())
                        val thumb = center + Offset(cos(radians).toFloat(), sin(radians).toFloat()) * radius
                        drawCircle(Color.Black.copy(alpha = 0.55f), 9.dp.toPx(), thumb)
                        drawCircle(Color.White, 8.dp.toPx(), thumb)
                        drawCircle(Color.hsl(selected.toFloat(), 0.72f, 0.57f), 5.dp.toPx(), thumb)
                    }
                }
            }
    )
}

private fun hueAt(offset: Offset): Int =
    (Math.toDegrees(atan2(offset.y, offset.x).toDouble()).roundToInt() + 360) % 360

@Composable
internal fun ThemeColorPicker(
    th: AppColors,
    paletteId: Int,
    customHue: Int,
    onThemeChange: (Int) -> Unit,
    onHueChange: (Int) -> Unit
) {
    var themeMenu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HueWheel(
            customHue, "自定义色相", th.accent,
            colorForHue = { Color.hsl(it.toFloat(), 0.55f, 0.5f) },
            onHueChange = onHueChange,
            modifier = Modifier.testTag("themeHueWheel")
        )
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) {
            TextButton(onClick = { themeMenu = true }, modifier = Modifier.testTag("themeMenu")) {
                Text(if (customHue >= 0) "自定义" else PALETTE_NAMES[paletteId], fontSize = 13.sp)
                Spacer(Modifier.width(4.dp))
                SheetIcon(SheetGlyph.ExpandMore, th.textSecondary, 16.dp)
            }
            DropdownMenu(expanded = themeMenu, onDismissRequest = { themeMenu = false }) {
                PALETTE_NAMES.forEachIndexed { index, name ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        modifier = Modifier.testTag("themeChoice:$index").semantics {
                            selected = customHue < 0 && index == paletteId
                        },
                        onClick = {
                            onThemeChange(index)
                            themeMenu = false
                        }
                    )
                }
            }
        }
    }
}
