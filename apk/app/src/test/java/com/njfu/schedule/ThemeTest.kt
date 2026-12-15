package com.njfu.schedule

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题系统的配色正确性测试。
 *
 * 主题好不好看不靠测试，但「文字看不看得清」「深色模式刺不刺眼」必须有保障——
 * 这两条是纯计算，正好能用单测钉住。
 */
class ThemeTest {

    /** WCAG 相对亮度对比度，1..21；正文文字建议 ≥ 4.5 */
    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance() + 0.05
        val lb = b.luminance() + 0.05
        return if (la > lb) la / lb else lb / la
    }

    @Test
    fun deerThemeIsAppendedToExistingPalettes() {
        assertEquals(12, PALETTE_NAMES.size)
        assertEquals(PALETTE_NAMES.size, PALETTES.size)
        assertEquals("鹿鸣", PALETTE_NAMES.last())
        assertEquals(PALETTE_NAMES.size, PALETTE_NAMES.toSet().size)
    }

    @Test
    fun oldPaletteIdsStillValid() {
        val oldNames = listOf("马卡龙", "海盐", "樱花", "抹茶", "薰衣草", "珊瑚", "晨雾", "奶油", "薄荷", "暮色", "星空")
        oldNames.forEachIndexed { i, n ->
            assertEquals("老 paletteId=$i 应仍是 $n", n, PALETTE_NAMES[i])
        }
    }

    @Test
    fun illustratedThemesSupportLightDarkAndCustomOverrides() {
        for (name in listOf("星空", "鹿鸣")) {
            val id = PALETTE_NAMES.indexOf(name)
            for (dark in listOf(false, true)) {
                val th = appColors(dark, id, -1)
                assertEquals(name == "星空", th.starry)
                assertEquals(name == "鹿鸣", th.deer)
                assertEquals(dark, th.dark)
                assertTrue(contrast(th.textSecondary, th.bg) >= 4.5)
                assertTrue(contrast(th.textSecondary, th.surface) >= 4.5)
                assertTrue(contrast(th.accent, th.surface) >= 4.5)
                assertNotEquals(appColors(dark, id - 1, -1).bg, th.bg)
                val custom = appColors(dark, id, 213)
                assertEquals(appColors(dark, 0, 213), custom)
                assertTrue(!custom.starry && !custom.deer)
            }
        }
    }

    @Test
    fun customColorsAndAccentLabelsAreReadable() {
        for (dark in listOf(false, true)) {
            for (id in PALETTE_NAMES.indices) {
                val th = appColors(dark, id, -1)
                assertTrue(contrast(th.accent, th.onAccent) >= 4.5)
            }
            for (hue in 0..359) {
                val th = appColors(dark, 0, hue)
                assertTrue(contrast(th.accent, th.onAccent) >= 4.5)
                (th.cardColors + cardColorFromHue(hue.toFloat(), dark)).forEach { (bg, fg) ->
                    assertTrue("dark=$dark hue=$hue contrast=${contrast(bg, fg)}", contrast(bg, fg) >= 4.5)
                }
            }
        }
    }

    @Test
    fun outOfRangePaletteIdIsClamped() {
        // 越界的 id 不能崩：负数夹到第一套，超大值夹到最后一套
        val first = appColors(dark = false, paletteId = 0, customHue = -1)
        val last = appColors(dark = false, paletteId = PALETTE_NAMES.lastIndex, customHue = -1)
        assertEquals("负数应夹到第一套", first.bg, appColors(dark = false, paletteId = -5, customHue = -1).bg)
        assertEquals("超大值应夹到最后一套", last.bg, appColors(dark = false, paletteId = 999, customHue = -1).bg)
    }

    @Test
    fun cardTextIsReadableInLightMode() {
        // 每套主题的每张卡片：文字对底色的对比度都要够（≥ 4.5 才算正文可读）
        PALETTE_NAMES.indices.forEach { i ->
            val th = appColors(dark = false, paletteId = i, customHue = -1)
            th.cardColors.forEachIndexed { k, (bg, fg) ->
                val c = contrast(bg, fg)
                assertTrue(
                    "${PALETTE_NAMES[i]} 第 $k 张卡片对比度只有 ${"%.2f".format(c)}（应 ≥ 4.5）",
                    c >= 4.5
                )
            }
        }
    }

    @Test
    fun cardTextIsReadableInDarkMode() {
        PALETTE_NAMES.indices.forEach { i ->
            val th = appColors(dark = true, paletteId = i, customHue = -1)
            th.cardColors.forEachIndexed { k, (bg, fg) ->
                val c = contrast(bg, fg)
                assertTrue(
                    "${PALETTE_NAMES[i]} 深色第 $k 张卡片对比度只有 ${"%.2f".format(c)}（应 ≥ 4.5）",
                    c >= 4.5
                )
            }
        }
    }

    @Test
    fun darkModeCardsAreNotBlinding() {
        // 深色模式的卡片底色不能太亮（v2.11 之前直接复用浅色那套，亮度 0.85+ 会刺眼）
        PALETTE_NAMES.indices.forEach { i ->
            val th = appColors(dark = true, paletteId = i, customHue = -1)
            th.cardColors.forEach { (bg, _) ->
                assertTrue(
                    "${PALETTE_NAMES[i]} 深色卡片亮度 ${"%.2f".format(bg.luminance())} 过高（应 < 0.2）",
                    bg.luminance() < 0.2
                )
            }
        }
    }

    @Test
    fun mainTextIsReadableOnBackground() {
        // 页面主文字对页面背景，两种模式都要够
        PALETTE_NAMES.indices.forEach { i ->
            listOf(true, false).forEach { dark ->
                val th = appColors(dark = dark, paletteId = i, customHue = -1)
                val c = contrast(th.textPrimary, th.bg)
                assertTrue(
                    "${PALETTE_NAMES[i]} ${if (dark) "深色" else "浅色"} 主文字对比度 ${"%.2f".format(c)}（应 ≥ 7）",
                    c >= 7.0
                )
            }
        }
    }

    @Test
    fun themesDifferInBackground() {
        // v2.11 起背景随主题变（旧版写死暖米色）。至少新增的 4 套要和马卡龙不同。
        val macaron = appColors(dark = false, paletteId = 0, customHue = -1)
        listOf("晨雾", "奶油", "薄荷", "暮色").forEach { name ->
            val i = PALETTE_NAMES.indexOf(name)
            val th = appColors(dark = false, paletteId = i, customHue = -1)
            assertNotEquals("$name 的背景应与马卡龙不同", macaron.bg, th.bg)
        }
    }

    @Test
    fun darkThemesDifferInBackground() {
        // 深色背景带主题色调，不能所有主题都同一个暖棕
        val a = appColors(dark = true, paletteId = 0, customHue = -1)       // 马卡龙
        val b = appColors(dark = true, paletteId = PALETTE_NAMES.indexOf("薄荷"), customHue = -1)
        assertNotEquals("马卡龙与薄荷的深色背景应不同", a.bg, b.bg)
    }

    @Test
    fun customHueOverridesPalette() {
        // 自定义色相（0..359）应完全覆盖主题色
        val base = appColors(dark = false, paletteId = 0, customHue = -1)
        val custom = appColors(dark = false, paletteId = 0, customHue = 200)
        assertNotEquals("自定义色相应改变强调色", base.accent, custom.accent)
        // 自定义模式下深色卡片也要压暗，不能沿用浅色亮度
        val darkCustom = appColors(dark = true, paletteId = 0, customHue = 200)
        darkCustom.cardColors.forEach { (bg, _) ->
            assertTrue("自定义深色卡片亮度应 < 0.2", bg.luminance() < 0.2)
        }
    }

    @Test
    fun invertFlipsDarkFlag() {
        // 反色由 currentAppColors 处理，这里确认 appColors 对 dark 参数本身是纯粹的
        val l = appColors(dark = false, paletteId = 0, customHue = -1)
        val d = appColors(dark = true, paletteId = 0, customHue = -1)
        assertTrue("浅色模式 dark 应为 false", !l.dark)
        assertTrue("深色模式 dark 应为 true", d.dark)
        // 两次调用同参数结果一致（无随机/无全局状态）
        assertEquals(l.bg, appColors(dark = false, paletteId = 0, customHue = -1).bg)
    }

    @Test
    fun sameCourseNameGetsStableColor() {
        // 同一门课在不同周/不同页必须同色（按名字哈希取色）
        val th = appColors(dark = false, paletteId = 0, customHue = -1)
        val a = th.cardColor("数据挖掘")
        val b = th.cardColor("数据挖掘")
        assertEquals(a, b)
    }
}
