package dev.flowroute.app

import dev.flowroute.app.data.VpnStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionHeroTest {
    @Test fun formatsZeroElapsed() {
        assertEquals("00:00:00", formatElapsed(0))
    }

    @Test fun formatsHoursMinutesSeconds() {
        assertEquals("01:01:01", formatElapsed(3_661))
        assertEquals("12:34:56", formatElapsed(45_296))
    }

    @Test fun keepsHoursAboveDay() {
        assertEquals("25:01:01", formatElapsed(90_061))
        assertEquals("100:00:00", formatElapsed(360_000))
    }

    @Test fun clampsNegativeElapsed() {
        assertEquals("00:00:00", formatElapsed(-5))
    }

    @Test fun channelSwitchRemainsAvailableWhileTrafficIsBlocked() {
        assertTrue(canSwitchChannel(VpnStatus.CONNECTED))
        assertTrue(canSwitchChannel(VpnStatus.BLOCKED))
        assertTrue(canSwitchChannel(VpnStatus.ERROR))
        assertFalse(canSwitchChannel(VpnStatus.CONNECTING))
    }
}
