package com.njfu.schedule

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PowerRefreshPolicyTest {
    @Test fun onlyOneHomeSessionReuseEvenWhenRenewalRedirectsBackToLogin() {
        val progress = MeterProgress(home=true,capture=false,fromSso=false)
        fun sample(stage:String) = progress.observe(stage,0,{true},false)
        repeat(2) { assertEquals(MeterStep.Continue,sample("login")) }
        assertEquals(MeterStep.Continue,sample("redirect"))
        repeat(2) { assertEquals(MeterStep.Continue,sample("login")) }
        assertEquals(MeterStep.ReuseSession,sample("login"))
        repeat(2) { assertEquals(MeterStep.Continue,sample("login")) }
        assertEquals(MeterStep.RequireLogin,sample("login"))
        assertEquals(MeterStep.RequireLogin,sample("unauthorized"))
        val http = MeterProgress(true,false,false)
        assertEquals(MeterStep.ReuseSession,http.observe("unauthorized",0,{true},false))
        assertEquals(MeterStep.RequireLogin,http.observe("unauthorized",1,{true},false))
    }

    @Test fun noAutomaticLoginWithoutCasOrDuringVerificationCaptureOrResumption() {
        for ((progress,stage,hasCas) in listOf(
            Triple(MeterProgress(true,false,false),"login",false),
            Triple(MeterProgress(true,false,false),"verify",true),
            Triple(MeterProgress(false,true,false),"login",true),
            Triple(MeterProgress(false,false,true),"login",true))) {
            repeat(2) { assertEquals(MeterStep.Continue,progress.observe(stage,0,{hasCas},true)) }
            assertEquals(MeterStep.RequireLogin,progress.observe(stage,2000,{hasCas},true))
        }
    }

    @Test fun stalledPagesRetryOnceButActiveQueriesAndRedirectsNeverReload() {
        for (stage in listOf("blank","waiting","outside","choose","opening","unknown","query","unchanged","redirect")) {
            val progress = MeterProgress(true,false,false)
            fun observe(now:Long) = progress.observe(stage,now,{error("should not inspect session")},false)
            assertEquals(MeterStep.Continue,observe(0))
            assertEquals(MeterStep.Continue,observe(5999))
            if (stage in listOf("query","unchanged","redirect")) {
                assertEquals(MeterStep.Continue,observe(6000))
                assertEquals(MeterStep.Stop,observe(10000))
            } else {
                assertEquals(MeterStep.Reload,observe(6000))
                assertEquals(MeterStep.Continue,observe(12000))
                assertEquals(MeterStep.Stop,observe(16000))
            }
        }
    }
    @Test fun resumeWaitsOnlyUntilExpiryAndBackoffCapsAtFifteenMinutes() {
        val retry = MeterRetry()
        val now = 2_000_000L
        assertEquals(1_000L,retry.waitMs(now, now-299_000, 0))
        assertEquals(0L, retry.waitMs(now, now-300_000, 0))
        val expected = listOf(60_000,120_000,240_000,480_000,900_000,900_000)
        var clock = now
        expected.forEach { delay ->
            retry.failed(clock)
            assertEquals(delay.toLong(),retry.waitMs(clock,0,clock))
            clock += delay
            assertEquals(0L,retry.waitMs(clock,0,0))
        }
        retry.reset()
        assertEquals(0L,retry.waitMs(clock,0,0))
    }
    private val now = 2_000_000L
    private fun due(bound:Boolean = true, busy:Boolean=false, expired:Boolean=false, foregroundService:Boolean=false,
        force:Boolean=false, attempt:Long=0, read:Long=0) =
        homeMeterDue(bound,busy,expired,foregroundService,force,now,attempt,read)

    @Test fun automaticAndManualShareEligibilityAndDoNotRestartBusyOrExpiredJobs() {
        assertTrue(due())
        assertFalse(due(read=now-299_999))
        assertTrue(due(read=now-300_000))
        assertFalse(due(attempt=now-59_999))
        assertTrue(due(attempt=now-60_000))
        assertTrue(due(force=true,attempt=now,read=now))
        assertFalse(due(bound=false,force=true))
        assertFalse(due(busy=true,force=true))
        assertFalse(due(expired=true,force=true))
        assertFalse(due(foregroundService=true,force=true))
    }

    @Test fun authAndTransientStatusHaveDistinctMeanings() {
        assertTrue(meterHttpIssue(401)!!.loginNeeded)
        listOf(403,404,429,500,503).forEach { assertFalse(meterHttpIssue(it)!!.loginNeeded) }
        assertNotEquals(meterHttpIssue(403)?.message,meterHttpIssue(503)?.message)
        assertNull(meterHttpIssue(200))
        assertNull(meterHttpIssue(302))
    }

    @Test fun rendererTimeoutAndCancellationIgnoreLateCallbacksAndAllowNextProbe() = runBlocking {
        var late: ((String?) -> Unit)? = null
        assertNull(meterProbe(timeoutMs=30) { late = it })
        late?.invoke("stale reply")
        assertEquals("new reply",meterProbe { it("new reply") })
        var consumed = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            meterProbe { late = it }; consumed = true
        }
        job.cancelAndJoin()
        late?.invoke("stale after cancel")
        assertFalse(consumed)
    }
}
