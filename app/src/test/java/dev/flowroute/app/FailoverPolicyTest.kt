package dev.flowroute.app

import dev.flowroute.app.data.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FailoverPolicyTest {
    @Test fun modeSelectionIsUnambiguous() {
        val group = ServerGroup("g", "Group", useQwdttFallback = true)
        assertEquals(ConnectionMode.AUTO, group.mode)
        for (mode in ConnectionMode.entries) {
            val changed = group.withMode(mode)
            assertEquals(mode, changed.mode)
            assertEquals(mode == ConnectionMode.AUTO, changed.useQwdttFallback)
            assertEquals(mode == ConnectionMode.QWDTT, changed.qwdttOnly)
        }
    }

    @Test fun manualFailureIgnoresUnusedHealthyNode() {
        val active = state(settings = AppSettings(strategy = BalanceStrategy.MANUAL, manualServerId = "a"))
            .copy(servers = listOf(server().copy(available = false), server().copy(id = "b", available = true)))
        assertTrue(FailoverPolicy.noUsableChannel(active, RoutingChannel.VLESS))
        assertFalse(FailoverPolicy.noUsableChannel(active.copy(settings = AppSettings()), RoutingChannel.VLESS))
    }

    @Test fun twoFailuresStartBackupAndThreeUninterruptedChecksReturnToVless() {
        val initial = state(group = ServerGroup("g", "Group", useQwdttFallback = true), qwdtt = listOf(qwdtt("q")))
        var node = server()
        var streak = 0
        var backup = false
        fun check(latency: Int): FailoverPolicy.Action {
            node = FailoverPolicy.checked(node, latency, 1, false)
            val decision = FailoverPolicy.decide(initial.copy(servers = listOf(node)), backup, streak, setOf("a"))
            streak = decision.consecutiveSuccesses
            return decision.action
        }
        assertEquals(FailoverPolicy.Action.KEEP, check(-1))
        assertEquals(FailoverPolicy.Action.START_BACKUP, check(-1))
        val failed = initial.copy(servers = listOf(node))
        assertEquals(FailoverPolicy.Action.NO_BACKUP, FailoverPolicy.decide(
            failed.copy(groups = listOf(initial.groups.single().withMode(ConnectionMode.VLESS))), false, 0, setOf("a")).action)
        assertEquals(FailoverPolicy.Action.KEEP, FailoverPolicy.decide(
            failed.copy(groups = listOf(initial.groups.single().withMode(ConnectionMode.QWDTT))), true, 3, setOf("a")).action)
        backup = true
        assertEquals(15_000L, FailoverPolicy.healthCheckDelay(initial, true))
        listOf(12, 14, -1, 21, 33).forEach { assertEquals(FailoverPolicy.Action.KEEP, check(it)) }
        assertEquals(FailoverPolicy.Action.RETURN_TO_VLESS, check(40))
    }

    @Test fun probeStopsAtFirstSuccess() = kotlinx.coroutines.runBlocking {
        var count = 0
        val latency = dev.flowroute.app.core.ChannelProbe.firstSuccess {
            if (++count == 1) throw java.io.IOException()
            123
        }
        assertEquals(123, latency)
        assertEquals(2, count)
        val urls = mutableSetOf<String>()
        assertEquals(-1, dev.flowroute.app.core.ChannelProbe.firstSuccess { urls.add(it); -1 })
        assertEquals(3, urls.size)
    }

    @Test fun profileFallbackRequiresConsentAndNeverBypassesChains() {
        val profile = RoutingProfile("p","Profile",listOf(ProfilePart(ProfilePartType.SERVER,"a")), allowQwdttBackup = true)
        var s = state(node = server().copy(available = false), group = ServerGroup("g","Group", useQwdttFallback = true),
            settings = AppSettings(profilesEnabled = true, profiles = listOf(profile), appProfiles = mapOf("app" to "p")))
        assertTrue(FailoverPolicy.needsQwdttForProfiles(s))
        assertFalse(FailoverPolicy.profileOnBackup(s, profile.copy(allowQwdttBackup = false)))
        assertFalse(FailoverPolicy.profileOnBackup(s, profile.copy(parts = profile.parts + profile.parts)))
        assertFalse(FailoverPolicy.profileOnBackup(s.copy(groups = listOf(ServerGroup("g","Group"))), profile))
        repeat(3) { index ->
            s = s.copy(servers = listOf(FailoverPolicy.checked(s.servers.single(), 50, 1L, true)))
            assertEquals(index < 2, FailoverPolicy.needsQwdttForProfiles(s))
        }
    }

    @Test fun onlyDefinitiveAuthRejectionsStopStartup() {
        assertEquals(null, dev.flowroute.app.core.qwdttDenial("Ошибка TURN, повторяем"))
        assertEquals(null, dev.flowroute.app.core.qwdttDenial("WRAP_AUTH_TIMEOUT"))
        assertEquals("QWDTT: пароль привязан к другому устройству",
            dev.flowroute.app.core.qwdttDenial("Фатальная ошибка: FATAL_AUTH: пароль привязан к другому устройству | ошибка"))
    }

    private fun server() = ServerNode(
        id = "a", groupId = "g", name = "A", host = "a.example.com", port = 443,
        outbound = JsonObject(emptyMap()),
    )

    private fun state(
        node: ServerNode = server(),
        group: ServerGroup = ServerGroup("g", "Test"),
        qwdtt: List<QwdttConfig> = emptyList(),
        settings: AppSettings = AppSettings(),
    ) = AppState(groups = listOf(group), selectedGroupId = "g", servers = listOf(node), qwdttConfigs = qwdtt, settings = settings)

    private fun qwdtt(id: String) = QwdttConfig(
        id = id, groupId = "g", name = "VK", peer = "192.0.2.1", hashes = "hash", password = "password",
    )

    @Test
    fun excludesServerOnlyAfterTwoConsecutiveFailures() {
        val first = FailoverPolicy.nextState(0, successful = false)
        assertEquals(1, first.first)
        assertEquals(true, first.second)
        val second = FailoverPolicy.nextState(first.first, successful = false)
        assertEquals(2, second.first)
        assertEquals(false, second.second)
    }

    @Test
    fun restoresServerAfterFirstSuccessfulCheck() {
        val recovered = FailoverPolicy.nextState(4, successful = true)
        assertEquals(0, recovered.first)
        assertEquals(true, recovered.second)
    }

    @Test
    fun checksFailuresMoreOftenWithoutHotStandby() {
        assertEquals(30_000L, FailoverPolicy.checkInterval(emptyList()))
    }

    @Test
    fun firstFailureSchedulesRetryWithoutFiveMinuteDelay() {
        assertEquals(5_000L, FailoverPolicy.checkInterval(listOf(server().copy(failedChecks = 1))))
    }

    @Test
    fun xrayTimeoutIsFailureRatherThanSuccessfulPing() {
        assertEquals(-1, FailoverPolicy.normalizePingDelay(10_000))
        assertEquals(-1, FailoverPolicy.normalizePingDelay(-1))
        assertEquals(250, FailoverPolicy.normalizePingDelay(250))
    }

    @Test
    fun healthMetadataDoesNotRestartCoreButFailedStickyServerDoes() {
        val state = state()
        val initial = FailoverPolicy.coreRouteKey(state)
        val afterFirstFailure = state.copy(servers = listOf(server().copy(
            available = true, latencyMs = -1, failedChecks = 1, checkedAt = 123456L,
        )))
        assertNotEquals(initial, FailoverPolicy.coreRouteKey(afterFirstFailure))
        assertEquals(initial, FailoverPolicy.coreRouteKey(state.copy(servers = listOf(server().copy(
            available = true, latencyMs = 120, failedChecks = 0, checkedAt = 223456L,
        )))))
    }

    @Test
    fun firstFailureDoesNotRestartCoreWithoutStickySessions() {
        val initialState = state(settings = AppSettings(stickySessions = false))
        val afterFirstFailure = initialState.copy(servers = listOf(server().copy(
            available = true, latencyMs = -1, failedChecks = 1, checkedAt = 123456L,
        )))
        assertEquals(FailoverPolicy.coreRouteKey(initialState), FailoverPolicy.coreRouteKey(afterFirstFailure))
    }

    @Test
    fun confirmedFailureAndRecoveryRestartCore() {
        val state = state()
        val initial = FailoverPolicy.coreRouteKey(state)
        val down = state.copy(servers = listOf(server().copy(available = false, failedChecks = 2)))
        assertNotEquals(initial, FailoverPolicy.coreRouteKey(down))
        val recovered = down.copy(servers = listOf(server().copy(available = true, failedChecks = 0)))
        assertNotEquals(FailoverPolicy.coreRouteKey(down), FailoverPolicy.coreRouteKey(recovered))
    }

    @Test
    fun availabilityDoesNotRestartCoreWhenAutomaticFailoverIsDisabled() {
        val state = state(settings = AppSettings(autoFailover = false))
        val down = state.copy(servers = listOf(server().copy(available = false, failedChecks = 2)))
        assertEquals(FailoverPolicy.coreRouteKey(state), FailoverPolicy.coreRouteKey(down))
    }

    @Test
    fun weightAndOutboundChangesUpdateCore() {
        val state = state()
        val initial = FailoverPolicy.coreRouteKey(state)
        assertNotEquals(initial, FailoverPolicy.coreRouteKey(state.copy(servers = listOf(server().copy(weight = 4)))))
        val changedOutbound = server().copy(outbound = JsonObject(mapOf("protocol" to JsonPrimitive("vless"))))
        assertNotEquals(initial, FailoverPolicy.coreRouteKey(state.copy(servers = listOf(changedOutbound))))
    }

    @Test
    fun enablingOrDisablingServerStillUpdatesCore() {
        val state = state()
        val initial = FailoverPolicy.coreRouteKey(state)
        assertNotEquals(initial, FailoverPolicy.coreRouteKey(state.copy(servers = listOf(server().copy(enabled = false)))))
    }

    @Test
    fun staleQwdttIsStoppedAndCurrentConfigIsKept() {
        val group = ServerGroup("g", "Test", useQwdttFallback = true)
        val active = state(group = group, qwdtt = listOf(qwdtt("q1")))
        assertFalse(FailoverPolicy.shouldStopQwdtt(active, "q1"))
        assertTrue(FailoverPolicy.shouldStopQwdtt(active.copy(qwdttConfigs = emptyList()), "q1"))
        assertTrue(FailoverPolicy.shouldStopQwdtt(active.copy(qwdttConfigs = listOf(qwdtt("q2"))), "q1"))
        assertTrue(FailoverPolicy.shouldStopQwdtt(active.copy(groups = listOf(group.copy(useQwdttFallback = false))), "q1"))
        val only = active.copy(groups = listOf(group.copy(useQwdttFallback = false, qwdttOnly = true)))
        assertFalse(FailoverPolicy.shouldStopQwdtt(only, "q1"))
    }

    @Test
    fun qwdttProfileIsRequiredOnlyWhenAssignedToApplication() {
        val profile = RoutingProfile("p1", "QWDTT", listOf(ProfilePart(ProfilePartType.QWDTT)))
        val unassigned = state(settings = AppSettings(profilesEnabled = true, profiles = listOf(profile)))
        assertFalse(FailoverPolicy.needsQwdttForProfiles(unassigned))
        val assigned = unassigned.copy(
            qwdttConfigs = listOf(qwdtt("q1")),
            settings = unassigned.settings.copy(appProfiles = mapOf("com.example.app" to "p1")),
        )
        assertTrue(FailoverPolicy.needsQwdttForProfiles(assigned))
        assertFalse(FailoverPolicy.shouldStopQwdtt(assigned, "q1"))
    }

    @Test
    fun assignedProfileDoesNotKeepQwdttFromPreviousGroup() {
        val profile = RoutingProfile("p1", "QWDTT", listOf(ProfilePart(ProfilePartType.QWDTT)))
        val assigned = state(
            qwdtt = listOf(qwdtt("q2")),
            settings = AppSettings(
                profilesEnabled = true,
                profiles = listOf(profile),
                appProfiles = mapOf("com.example.app" to "p1"),
            ),
        )

        assertTrue(FailoverPolicy.shouldStopQwdtt(assigned, "q1"))
        assertFalse(FailoverPolicy.shouldStopQwdtt(assigned, "q2"))
        assertTrue(FailoverPolicy.shouldStopQwdtt(assigned.copy(qwdttConfigs = emptyList()), "q1"))
    }

    @Test
    fun requiredProfileQwdttUsesFailureRetryDelay() {
        val profile = RoutingProfile("p1", "QWDTT", listOf(ProfilePart(ProfilePartType.QWDTT)))
        val unassigned = state(settings = AppSettings(profilesEnabled = true, profiles = listOf(profile)))
        assertEquals(FailoverPolicy.STABLE_CHECK_INTERVAL_MS, FailoverPolicy.healthCheckDelay(unassigned, qwdttActive = false))

        val assigned = unassigned.copy(settings = unassigned.settings.copy(appProfiles = mapOf("com.example.app" to "p1")))
        assertEquals(FailoverPolicy.FAILURE_CHECK_INTERVAL_MS, FailoverPolicy.healthCheckDelay(assigned, qwdttActive = false))
        assertEquals(FailoverPolicy.RECOVERY_INTERVAL_MS, FailoverPolicy.healthCheckDelay(assigned, qwdttActive = true))
    }

    @Test
    fun profileQwdttIsNotTheMainVpnChannel() {
        val profile = RoutingProfile("p1", "QWDTT", listOf(ProfilePart(ProfilePartType.QWDTT)))
        val profiles = state(settings = AppSettings(
            profilesEnabled = true,
            profiles = listOf(profile),
            appProfiles = mapOf("com.example.app" to "p1"),
        ))
        assertFalse(FailoverPolicy.usesQwdttAsMainChannel(profiles, qwdttActive = true))
        assertTrue(FailoverPolicy.usesQwdttAsMainChannel(profiles.copy(settings = profiles.settings.copy(profilesEnabled = false)), qwdttActive = true))
    }

    @Test
    fun strictRecoveryRequiresQwdttForAssignedProfiles() {
        val profile = RoutingProfile("p1", "QWDTT", listOf(ProfilePart(ProfilePartType.QWDTT)))
        val unassigned = state(settings = AppSettings(profilesEnabled = true, profiles = listOf(profile)))
        assertFalse(FailoverPolicy.requiresQwdtt(unassigned))
        val assigned = unassigned.copy(settings = unassigned.settings.copy(appProfiles = mapOf("com.example.app" to "p1")))
        assertTrue(FailoverPolicy.requiresQwdtt(assigned))
    }

    @Test
    fun qwdttOnlyRemainsMainChannelWithProfilesEnabled() {
        val profiles = state(
            group = ServerGroup("g", "Test", qwdttOnly = true),
            settings = AppSettings(profilesEnabled = true),
        )
        assertTrue(FailoverPolicy.requiresQwdtt(profiles))
        assertTrue(FailoverPolicy.usesQwdttAsMainChannel(profiles, qwdttActive = true))
    }
}
