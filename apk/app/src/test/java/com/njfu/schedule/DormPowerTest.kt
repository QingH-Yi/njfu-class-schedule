package com.njfu.schedule

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class DormPowerTest {
    @Test fun customHomeShortcutsReturnToTheBalanceCardWithoutOpeningAWebsite() {
        val calls = mutableListOf<String>()
        fun press(id:String,bound:Boolean=true,expired:Boolean=false,busy:Boolean=false) {
            handleHomeMeterShortcut(id,bound,expired,busy,{calls += "show card"},{calls += "refresh"},{calls += it})
        }
        press("electricity")
        press("powerWeb",busy=true)
        assertEquals(listOf("show card","refresh","show card"),calls)
        calls.clear()
        press("electricity",bound=false)
        press("powerWeb",expired=true)
        press("icard")
        assertEquals(listOf("powerWeb","powerWeb","icard"),calls)
    }
    private val dorm = Dorm(BAIMA_SERVICE, "测试苑9幢", "9-101")
    private fun reading(value: String, match: Dorm = dorm) = JsonObject().apply {
        addProperty("stage","reading")
        addProperty("value",value)
        add("profile",match.json())
    }

    @Test fun preservesDecimalsAndDebtAcrossRestarts() {
        listOf("0.00", "42.60", "-7.12").forEach {
            val expected = PowerRecord(dorm,it,100)
            assertEquals(expected,PowerRecord.fromPage(reading(it),dorm,100))
            assertEquals(expected,PowerRecord.parse(expected.encode()))
        }
    }

    @Test fun noAmountsOutsideTheBoundMeterOrArbitraryScriptInput() {
        listOf(dorm.copy(room="9-102"),dorm.copy(building="测试苑7幢"),dorm.copy(service="其他电费"),
            dorm.copy(floor="2")).forEach {
            assertNull(PowerRecord.fromPage(reading("15.00",it),dorm,1))
        }
        listOf("Infinity","0元","NaN","1.2.3","-","").forEach {
            assertNull(PowerRecord.fromPage(reading(it),dorm,1))
        }
        assertFalse(dorm.copy(room="1';alert(1)").valid())
        assertFalse(dorm.copy(service="立即支付电费").valid())
        assertNull(PowerRecord.parse("{}"))
    }

    @Test fun importOnlyAcceptsDormData() {
        val source = dorm.json().apply {
            addProperty("value","330.00")
            addProperty("url","https://example.org/")
        }
        assertEquals(dorm,Dorm.parse(source))
        assertEquals("",PowerRecord(Dorm.parse(source)!!).value)
        assertFalse(Dorm.parse(source)!!.json().has("url"))
    }

    @Test fun estimateNeedsConsumptionAndResetsOnRechargeOrRoomChange() {
        val hour = 3600000L
        val original = PowerRecord(dorm,"120.00",hour)
        val early = PowerRecord(dorm,"118.00",hour*2).withHistory(original)
        assertNull(early.daysLeft())
        val next = PowerRecord(dorm,"112.00",hour*25).withHistory(early)
        assertEquals("14.0", PowerRecord.parse(next.encode())!!.daysLeft())
        assertNull(PowerRecord(dorm,"115.00",hour*27).withHistory(next).daysLeft())
        assertNull(PowerRecord(dorm.copy(room="9-107"),"99.00",hour*33).withHistory(next).daysLeft())
    }

    @Test fun feeIsNeitherAnEnergyReadingNorAnEstimatedTariff() {
        val previous = PowerRecord(dorm,"30.00",3600000L)
        val page = reading("0.00").apply { addProperty("unit","元") }
        val zeroFee = PowerRecord.fromPage(page,dorm,86400000L)!!.withHistory(previous)
        assertEquals("0.00 元", zeroFee.readingLabel())
        assertNull(zeroFee.daysLeft())
        assertTrue(zeroFee.updatedLabel().startsWith("上次确认"))
        assertEquals(zeroFee, PowerRecord.parse(zeroFee.encode()))
        val both = reading("12.5").apply { addProperty("unit","度"); addProperty("fee","-0.50") }
        val fresh = PowerRecord.fromPage(both,dorm,99999999L)!!.withHistory(zeroFee)
        assertEquals("12.5 度", fresh.readingLabel())
        assertEquals("-0.50", PowerRecord.parse(fresh.encode())!!.fee)
        assertNull(fresh.daysLeft())
        assertNull(PowerRecord.fromPage(reading("99").apply { addProperty("unit","积分") },dorm,100L))
        assertEquals("—", PowerRecord(dorm).readingLabel())
    }
}
