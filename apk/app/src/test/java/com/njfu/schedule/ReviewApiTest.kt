package com.njfu.schedule

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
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
 * 点评网络层的纯逻辑测试：响应解析、设备 ID、时间标签。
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
    }

    private fun reviewJson(
        id: Long = 1, rating: Int = 2, content: String = "好", likes: Int = 3,
        createdAt: Long = 1000, mine: Boolean = false, liked: Boolean = false
    ) = JSONObject().apply {
        put("id", id); put("rating", rating); put("content", content); put("likes", likes)
        put("createdAt", createdAt); put("mine", mine); put("liked", liked)
        put("course", "高数"); put("teacher", "张老师")
    }

    @Test
    fun parseListMapsFields() {
        val obj = JSONObject().apply {
            put("reviews", JSONArray().apply {
                put(reviewJson(id = 7, rating = 2, content = "讲得好", likes = 5, mine = true, liked = true))
                put(reviewJson(id = 8, rating = 1, content = "一般", likes = 0))
            })
            put("total", 2); put("recommended", 1); put("recommendRate", 0.5)
        }
        val r = ReviewApi.parseList(obj)
        assertEquals(2, r.total)
        assertEquals(1, r.recommended)
        assertEquals(0.5, r.recommendRate!!, 0.0001)
        assertEquals(2, r.reviews.size)
        val first = r.reviews[0]
        assertEquals(7L, first.id)
        assertTrue("rating=2 是推荐", first.recommend)
        assertTrue(first.mine)
        assertTrue(first.liked)
        assertEquals(5, first.likes)
        assertEquals("讲得好", first.content)
        assertFalse("rating=1 是不推荐", r.reviews[1].recommend)
    }

    @Test
    fun parseListHandlesEmptyAndNullRate() {
        val obj = JSONObject().apply {
            put("reviews", JSONArray())
            put("total", 0)
            put("recommendRate", JSONObject.NULL)
        }
        val r = ReviewApi.parseList(obj)
        assertEquals(0, r.total)
        assertNull("没有点评时推荐率为 null", r.recommendRate)
        assertTrue(r.reviews.isEmpty())
    }

    @Test
    fun parseListToleratesMissingReviewsArray() {
        val r = ReviewApi.parseList(JSONObject())
        assertTrue(r.reviews.isEmpty())
        assertEquals(0, r.total)
    }

    @Test
    fun parseListTreatsUnknownRatingAsNotRecommend() {
        // 服务端 CHECK 约束保证只有 1/2；万一来了脏数据，按"不推荐"处理而不是崩
        val r = ReviewApi.parseList(JSONObject().apply {
            put("reviews", JSONArray().put(reviewJson(rating = 9)))
        })
        assertFalse(r.reviews[0].recommend)
    }

    @Test
    fun deviceIdIsStableUuid() {
        val a = ReviewApi.deviceId()
        val b = ReviewApi.deviceId()
        assertEquals("同一个设备应返回同一个 id", a, b)
        assertTrue("应为 UUID v4 形状", Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(a))
        // 存在本机，重启后仍是同一个
        assertEquals(a, Repository.reviewDeviceId)
        Repository.reviewDeviceId = ""
    }

    @Test
    fun timeLabelBuckets() {
        // 用真实量级的时间戳（1970 年附近减 29 天会变成负数，那就不是在测时间标签了）
        val now = 1_762_000_000L   // 2025-11 初
        assertEquals("刚刚", ReviewApi.timeLabel(now - 10, now))
        assertEquals("刚刚", ReviewApi.timeLabel(now - 59, now))
        assertEquals("1 分钟前", ReviewApi.timeLabel(now - 60, now))
        assertEquals("5 分钟前", ReviewApi.timeLabel(now - 300, now))
        assertEquals("1 小时前", ReviewApi.timeLabel(now - 3600, now))
        assertEquals("23 小时前", ReviewApi.timeLabel(now - 86399, now))
        assertEquals("1 天前", ReviewApi.timeLabel(now - 86400, now))
        assertEquals("29 天前", ReviewApi.timeLabel(now - 86400 * 29, now))
        // 30 天以上走日期
        val label = ReviewApi.timeLabel(now - 86400 * 45, now)
        assertTrue("30 天以上应显示日期：$label", Regex("^\\d{1,2}月\\d{1,2}日$").matches(label))
        assertEquals("无效时间返回空", "", ReviewApi.timeLabel(0, now))
        // 时钟偏差（服务端比本机快）：不显示负数
        assertEquals("未来时间显示刚刚", "刚刚", ReviewApi.timeLabel(now + 300, now))
    }

    @Test
    fun disabledWhenBaseUrlBlank() {
        // BASE_URL 为空时功能整体隐藏，所有接口直接返回未配置
        if (ReviewApi.BASE_URL.isBlank()) {
            assertFalse(ReviewApi.enabled)
            val r = ReviewApi.list("高数", "张")
            assertTrue(r is ReviewApi.Result.Fail)
            assertEquals("点评服务未配置", (r as ReviewApi.Result.Fail).error)
        } else {
            assertTrue(ReviewApi.enabled)
        }
    }
}
