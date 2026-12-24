package com.njfu.schedule

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk=[34])
class PowerPageLifecycleTest {
    @Test fun mountedServicePausesWhenAnotherAppTakesFocusAndNeverReopensLoginOnResume() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val calls = mutableListOf<String>()
        val release = observeMeterPage(owner.lifecycle, { calls += "open" }, { calls += "pause" },
            { calls += "resumeExisting" }, { calls += "close" })
        owner.registry.currentState = Lifecycle.State.STARTED
        assertTrue(calls.isEmpty())
        owner.registry.currentState = Lifecycle.State.RESUMED
        owner.registry.currentState = Lifecycle.State.CREATED
        owner.registry.currentState = Lifecycle.State.RESUMED
        release()
        owner.registry.currentState = Lifecycle.State.CREATED
        owner.registry.currentState = Lifecycle.State.RESUMED
        assertEquals(listOf("open","pause","resumeExisting","close"),calls)
    }
    private fun checkInterrupt(action:(DormPower)->Unit) {
        val state = DormPower(ApplicationProvider.getApplicationContext<Context>(), "")
        val confirmed = PowerRecord(Dorm("模拟电费","测试楼","9-101"),"8.00",1_000)
        val pending = Job()
        try {
            // Set only synthetic job/record state. Do not attach a profile or load a web page.
            state.javaClass.getDeclaredMethod("setRecord",PowerRecord::class.java).apply { isAccessible=true }.invoke(state,confirmed)
            state.javaClass.getDeclaredMethod("setBusy",Boolean::class.javaPrimitiveType).apply { isAccessible=true }.invoke(state,true)
            state.javaClass.getDeclaredField("inPowerPage").apply { isAccessible=true }.setBoolean(state,true)
            state.javaClass.getDeclaredField("task").apply { isAccessible=true }.set(state,pending)
            action(state)
            assertTrue("an inactive bound page kept polling",pending.isCancelled)
            assertFalse(state.busy)
            assertEquals(confirmed,state.record)
        } finally { state.dispose(); pending.cancel() }
    }

    @Test fun closingBoundPageCancelsItsPendingReadWithoutChangingConfirmedValue() =
        checkInterrupt { it.leave() }

    @Test fun backgroundPausesReadAndLeavingBeforeResumeNeverResurrectsIt() = checkInterrupt {
        it.pausePage()
        assertFalse(it.busy)
        it.leave()
        it.resumePage()
        assertFalse(it.busy)
    }
}
