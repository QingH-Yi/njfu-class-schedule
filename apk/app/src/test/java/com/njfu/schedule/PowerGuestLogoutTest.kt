package com.njfu.schedule

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk=[34])
class PowerGuestLogoutTest {
    @Test fun explicitLogoutRotatesTheTemporaryGuestIdentityWithoutTouchingAnotherOwner() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val authenticatedFixture = SchoolSession.profile(ctx,"offline-qa-owner")
        val firstGuest = SchoolSession.profile(ctx,"")
        val power = DormPower(ctx,"")
        try {
            assertFalse(power.canRemember)
            power.logout()
            assertNotEquals(firstGuest,SchoolSession.profile(ctx,""))
            assertEquals(authenticatedFixture,SchoolSession.profile(ctx,"offline-qa-owner"))
            assertNull(power.record)
        } finally { power.dispose() }
    }
}
