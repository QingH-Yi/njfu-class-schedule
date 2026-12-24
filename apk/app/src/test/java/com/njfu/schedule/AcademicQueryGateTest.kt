package com.njfu.schedule

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class AcademicQueryGateTest {
    private val key = SchoolReadKey("sample-A",LocalDate.of(2026,12,24),"2026-2027-1","exams")
    @Test fun sixtySecondsFromSuccessfulCompletionNotFromStart() = runBlocking {
        var ms=0L; var calls=0
        val gate=AcademicReadGate(this){ms}
        suspend fun get() = gate.read(key) { calls++; ms+=2_000; SchoolRead("fixture",true) }
        assertFalse(get().reused)
        ms+=59_999
        assertTrue(get().reused)
        assertEquals(1,calls)
        ms++
        assertFalse(get().reused)
        assertEquals(2,calls)
    }

    @Test fun failuresAndPartialRecordsAreNeverReplayedAsSuccess() = runBlocking {
        var ms=100L;var calls=0
        val gate=AcademicReadGate(this){ms}
        suspend fun get()=gate.read(key){calls++;SchoolRead("partial or failed")}
        assertEquals("partial or failed",get().value?.raw)
        ms+=29_999
        val limited=get()
        assertNull(limited.value);assertTrue(limited.notice.contains("1 秒后"))
        ms++
        assertEquals("partial or failed",get().value?.raw)
        assertEquals(2,calls)
    }

    @Test fun observerCanLeaveAndReenterWithoutDuplicatingOrQueuingUnrelatedWork() = runBlocking {
        val gate=AcademicReadGate(this){0L}
        val start=CompletableDeferred<Unit>();val finish=CompletableDeferred<Unit>();var calls=0
        suspend fun get()=gate.read(key){calls++;start.complete(Unit);finish.await();SchoolRead("fixture",true)}
        val first=async { get() }
        start.await()
        first.cancelAndJoin()
        val joined=async(start=CoroutineStart.UNDISPATCHED){get()}
        assertNull(gate.read(key.copy(operation="selection")) { error("should not queue") }.value)
        finish.complete(Unit)
        assertEquals("fixture",joined.await().value?.raw)
        assertTrue(joined.await().notice.contains("合并"))
        assertEquals(1,calls)
    }

    @Test fun schoolRequestedLongerDelayIsNotShortenedToThirtySeconds() = runBlocking {
        var ms=0L; val gate=AcademicReadGate(this){ms}; var calls=0
        suspend fun get()=gate.read(key){calls++;SchoolRead("教务查询过于频繁，请在 120 秒后重试。")}
        get();ms=61_000
        assertTrue(get().notice.contains("59 秒后"));assertEquals(1,calls)
        ms=120_000;get();assertEquals(2,calls)
    }

    @Test fun keysSeparateUsersDatesTermsAndExplicitSemesterAndResetCancelsFlight() = runBlocking {
        val gate=AcademicReadGate(this){0L}
        var calls=0
        for (k in listOf(key,key.copy(owner="sample-B"),key.copy(date=key.date.plusDays(1)),
            key.copy(term="2025-2026-1"),key.copy(params="2025-2026-2"),key.copy(session=2))) {
            assertFalse(gate.read(k){calls++;SchoolRead("data",true)}.reused)
        }
        assertEquals(6,calls)
        gate.reset()
        val start=CompletableDeferred<Unit>()
        val old=async { gate.read(key){start.complete(Unit);awaitCancellation()} }
        start.await();gate.reset();old.join()
        assertTrue(old.isCancelled)
        assertEquals("new",gate.read(key){SchoolRead("new",true)}.value?.raw)
    }

    @Test fun schoolWideCooldownAppliesToOtherSectionsAndSurvivesLoginReset() = runBlocking {
        var ms=100L
        val gate=AcademicReadGate(this){ms}
        gate.read(key){SchoolRead("教务暂不可用，请在 1000000000000 秒后重试。")}
        ms+=101_000L
        gate.reset()
        val result=gate.read(key.copy(owner="sample-B",operation="selection")) { error("must not contact the school") }
        assertNull(result.value)
        assertTrue(result.notice.contains("999999999899 秒"))
    }


    @Test fun explicitAuthWinsOverQueuedReadsAndFailureCannotLeaveSchoolPaused() {
        val p=AcademicAuthPriority()
        val before=p.ticket();assertTrue(p.accepts(before))
        val events=mutableListOf<String>()
        val ex=runCatching {
            p.withAuth({events+="wake";true},{events+="resume"}) {
                assertNull(p.ticket());assertFalse(p.accepts(before))
                p.withAuth({events+="wake";true},{events+="resume"}) {
                    assertNull(p.ticket());events+="verify"
                }
                assertNull(p.ticket());error("fixture authentication failed")
            }
        }
        assertTrue(ex.isFailure)
        assertEquals(listOf("wake","wake","verify","resume","resume"),events)
        assertFalse(p.accepts(before));assertTrue(p.accepts(p.ticket()))
    }
}
