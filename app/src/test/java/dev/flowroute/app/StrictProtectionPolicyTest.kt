package dev.flowroute.app

import dev.flowroute.app.data.StrictProtectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictProtectionPolicyTest {
    @Test fun retriesUseBoundedBackoff() {
        assertEquals(5_000L, StrictProtectionPolicy.retryDelay(0))
        assertEquals(10_000L, StrictProtectionPolicy.retryDelay(1))
        assertEquals(20_000L, StrictProtectionPolicy.retryDelay(2))
        assertEquals(40_000L, StrictProtectionPolicy.retryDelay(3))
        assertEquals(60_000L, StrictProtectionPolicy.retryDelay(4))
        assertEquals(60_000L, StrictProtectionPolicy.retryDelay(20))
    }

    @Test fun blocksOnlyVpnWithBothChannelsUnavailable() {
        assertTrue(StrictProtectionPolicy.shouldBlock(true, true, true, true))
        assertFalse(StrictProtectionPolicy.shouldBlock(false, true, true, true))
        assertFalse(StrictProtectionPolicy.shouldBlock(true, false, true, true))
        assertFalse(StrictProtectionPolicy.shouldBlock(true, true, false, true))
        assertFalse(StrictProtectionPolicy.shouldBlock(true, true, true, false))
    }
}
