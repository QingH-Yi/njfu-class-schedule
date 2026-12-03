package com.njfu.schedule

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 投票网络层的纯逻辑测试：响应解析、设备 ID、推荐率标签。
 * 走 Robolectric 是因为 org.json 在纯 JVM 下是桩实现（情侣码测试踩过这个坑）。
 * 不发任何网络请求。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ReviewApiTest {

    @Before
    fun setUp() {
        Repository.init(ApplicationProvider.getApplicationContext<Context>())
        Repository.reviewDeviceId = ""
        ReviewApi.enabledOverride = null
    }

    @Test
    fun parseTallyMapsFields() {
        val t = ReviewApi.parseTally(JSONObject().apply {
            put("recommend", 3); put("notRecommend", 1); put("total", 4)
            put("rate", 0.75); put("mine", true)
        })
        assertEquals(3, t.recommend)
        assertEquals(1, t.notRecommend)
        assertEquals(4, t.total)
        assertEquals(0.75, t.rate!!, 0.0001)
        assertEquals(true, t.mine)
    }

    @Test
    fun parseTallyHandlesNoVotes() {
        val t = ReviewApi.parseTally(JSONObject().apply {
            put("recommend", 0); put("notRecommend", 0); put("total", 0)
            put("rate", JSONObject.NULL); put("mine", JSONObject.NULL)
        })
        assertEquals(0, t.total)
        assertNull("没人投时 rate 为 null", t.rate)
        assertNull("没投过 mine 为 null", t.mine)
    }

    @Test
    fun parseTallyMineFalseIsNotConfusedWithNull() {
        // 投了"不推荐"：mine=false，不能被当成"没投过"
        val t = ReviewApi.parseTally(JSONObject().apply {
            put("recommend", 0); put("notRecommend", 1); put("total", 1)
            put("rate", 0.0); put("mine", false)
        })
        assertEquals(false, t.mine)
        assertEquals(0.0, t.rate!!, 0.0001)
    }

    @Test
    fun parseTallyToleratesMissingMine() {
        val t = ReviewApi.parseTally(JSONObject().apply {
            put("recommend", 2); put("notRecommend", 0)
        })
        assertNull(t.mine)
        assertEquals("total 缺失时用 recommend+notRecommend 补", 2, t.total)
    }

    @Test
    fun rateLabel() {
        assertEquals("还没人投", ReviewApi.rateLabel(ReviewApi.Tally(0, 0, 0, null, null)))
        assertEquals("100% 推荐", ReviewApi.rateLabel(ReviewApi.Tally(5, 0, 5, 1.0, true)))
        assertEquals("67% 推荐", ReviewApi.rateLabel(ReviewApi.Tally(2, 1, 3, 0.667, null)))
        assertEquals("0% 推荐", ReviewApi.rateLabel(ReviewApi.Tally(0, 3, 3, 0.0, false)))
    }

    @Test
    fun percentRoundsInsteadOfTruncating() {
        // 0.667 * 100 在浮点下是 66.69999，截断会显示 66%，必须四舍五入
        assertEquals(67, ReviewApi.percent(0.667))
        assertEquals(67, ReviewApi.percent(2.0 / 3.0))
        assertEquals(50, ReviewApi.percent(0.5))
        assertEquals(100, ReviewApi.percent(1.0))
        assertEquals(0, ReviewApi.percent(0.0))
        // 越界夹住，不显示 101% 或 -1%
        assertEquals(100, ReviewApi.percent(1.2))
        assertEquals(0, ReviewApi.percent(-0.1))
    }

    @Test
    fun deviceIdIsStableUuid() {
        val a = ReviewApi.deviceId()
        val b = ReviewApi.deviceId()
        assertEquals("同一个设备应返回同一个 id", a, b)
        assertTrue("应为 UUID v4 形状", Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(a))
        assertEquals(a, Repository.reviewDeviceId)
        Repository.reviewDeviceId = ""
    }

    @Test
    fun enabledFollowsBaseUrlAndOverride() {
        ReviewApi.enabledOverride = null
        assertTrue("配置了地址应启用", ReviewApi.enabled)
        ReviewApi.enabledOverride = false
        assertFalse(ReviewApi.enabled)
        val r = ReviewApi.tally("高数", "张")
        assertTrue(r is ReviewApi.Result.Fail)
        assertEquals("投票服务未配置", (r as ReviewApi.Result.Fail).error)
        ReviewApi.enabledOverride = null
    }
}
