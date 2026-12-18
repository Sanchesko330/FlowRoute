package dev.flowroute.app.data

object FailoverPolicy {
    const val STABLE_CHECK_INTERVAL_MS = 5 * 60_000L
    const val FAILURE_CHECK_INTERVAL_MS = 30_000L

    fun nextState(previousFailures: Int, successful: Boolean): Pair<Int, Boolean> {
        if (successful) return 0 to true
        val failures = previousFailures + 1
        return failures to (failures < 2)
    }

    fun checkInterval(servers: List<ServerNode>): Long =
        if (servers.any { it.enabled && (it.available == false || it.failedChecks > 0) }) FAILURE_CHECK_INTERVAL_MS
        else STABLE_CHECK_INTERVAL_MS

    fun normalizePingDelay(delayMs: Int): Int = if (delayMs in 0 until 10_000) delayMs else -1

    fun coreRouteKey(state: AppState): List<String> {
        val group = state.activeGroup()
        val qwdttId = state.qwdttConfigs.firstOrNull { it.groupId == group?.id }?.id.orEmpty()
        return listOf(group?.id.orEmpty(), group?.qwdttOnly.toString(), group?.useQwdttFallback.toString(), qwdttId, state.settings.toString()) +
            state.routes.filter { it.enabled }.map { "${it.id}:${it.action}:${it.values}:${it.serverId}:${it.groupId}" } +
            state.probeServers().map { server ->
                val available = !state.settings.autoFailover || server.available != false
                val stickyHealth = if (state.settings.autoFailover && state.settings.stickySessions) {
                    ":${server.latencyMs?.let { it >= 0 } != false}"
                } else ""
                "${server.id}:${server.groupId}:$available:${server.weight}:${server.outbound}$stickyHealth"
            }
    }

    fun needsQwdttForProfiles(state: AppState): Boolean = state.settings.profilesEnabled &&
        state.settings.profiles.any { p -> p.parts.any { it.type == ProfilePartType.QWDTT } }

    fun shouldStopQwdtt(state: AppState, runningConfigId: String): Boolean {
        if (needsQwdttForProfiles(state)) return false
        val group = state.activeGroup()
        val expected = state.qwdttConfigs.firstOrNull { it.groupId == group?.id }
        return expected == null || expected.id != runningConfigId ||
            (group?.useQwdttFallback != true && group?.qwdttOnly != true)
    }
}
