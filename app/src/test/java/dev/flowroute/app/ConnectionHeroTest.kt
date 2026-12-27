package dev.flowroute.app

import dev.flowroute.app.data.*
import kotlinx.serialization.json.JsonObject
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

    @Test fun stopRemainsAvailableWithoutServers() {
        assertTrue(canToggleVpn(VpnStatus.CONNECTED, false))
        assertTrue(canToggleVpn(VpnStatus.BLOCKED, false))
        assertFalse(canToggleVpn(VpnStatus.DISCONNECTED, false))
        assertFalse(canToggleVpn(VpnStatus.CONNECTING, true))
    }

    @Test fun automaticFallbackCanBeOverriddenWithoutChangingSavedMode() {
        val group = ServerGroup("g", "Test", useQwdttFallback = true)
        val active = AppState(groups = listOf(group))
        val selected = active.copy(groups = listOf(group.copy(channelRevision = 1)))
        assertFalse(FailoverPolicy.coreRouteKey(active) == FailoverPolicy.coreRouteKey(selected))
        assertFalse(selected.activeGroup()!!.qwdttOnly)
    }

    @Test fun failedServersDoNotShowConnectedWithoutWorkingBackup() {
        val failed = ServerNode("a", groupId = "g", name = "Test", host = "example.org",
            port = 443, outbound = JsonObject(emptyMap()), available = false)
        val state = AppState(groups = listOf(ServerGroup("g", "Group")), servers = listOf(failed))
        assertTrue(FailoverPolicy.noUsableChannel(state, RoutingChannel.VLESS))
        assertFalse(FailoverPolicy.noUsableChannel(state, RoutingChannel.QWDTT))
        assertFalse(FailoverPolicy.noUsableChannel(state.copy(servers = listOf(failed.copy(available = true))), RoutingChannel.VLESS))
    }

    @Test fun sshPinMustMatchTheHostKey() {
        val pin = "SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0"
        assertTrue(dev.flowroute.app.core.matchesHostKey("abc".toByteArray(), pin))
        assertFalse(dev.flowroute.app.core.matchesHostKey("different".toByteArray(), pin))
    }
}
