package dev.flowroute.app.data

object FailoverPolicy {
    const val STABLE_CHECK_INTERVAL_MS = 30_000L
    const val FAILURE_CHECK_INTERVAL_MS = 5_000L
    const val RECOVERY_INTERVAL_MS = 15_000L
    const val RECOVERY_CHECKS = 3

    fun selectedServers(state: AppState): List<ServerNode> = state.activeServers().filter {
        it.enabled && (state.settings.strategy != BalanceStrategy.MANUAL || it.id == state.settings.manualServerId)
    }

    fun routeWorks(state: AppState, working: (ServerNode) -> Boolean): Boolean {
        val nodes = selectedServers(state)
        if (state.settings.strategy != BalanceStrategy.CHAIN) return nodes.any(working)
        val chain = ChainPoolPolicy.resolve(state.settings, nodes)
        return nodes.any { it.id == chain.chainExitId && working(it) } &&
            nodes.any { it.id in chain.chainEntryIds && working(it) }
    }

    fun backupTargets(state: AppState, profile: RoutingProfile): List<ServerNode> {
        if (!profile.allowQwdttBackup || state.activeGroup()?.mode != ConnectionMode.AUTO) return emptyList()
        val part = profile.parts.singleOrNull() ?: return emptyList()
        return state.servers.filter { it.enabled && when (part.type) {
            ProfilePartType.SERVER -> it.id == part.id
            ProfilePartType.GROUP -> it.groupId == part.id
            else -> false
        } }
    }

    fun profileOnBackup(state: AppState, profile: RoutingProfile): Boolean {
        val targets = backupTargets(state, profile)
        return targets.isNotEmpty() && targets.all { it.available == false || it.recoveryStreak > 0 }
    }

    fun monitoredServers(state: AppState): List<ServerNode> {
        if (!state.settings.profilesEnabled) return selectedServers(state)
        val assigned = assignedProfiles(state)
        val parts = assigned.flatMap { it.parts }
        val servers = parts.filter { it.type == ProfilePartType.SERVER }.map { it.id }.toSet()
        val groups = parts.filter { it.type == ProfilePartType.GROUP }.map { it.id }.toSet()
        return state.servers.filter { it.enabled && (it.id in servers || it.groupId in groups) }
    }

    private fun assignedProfiles(state: AppState) =
        state.settings.profiles.filter { it.id in state.settings.appProfiles.values }

    enum class Action { KEEP, START_BACKUP, RETURN_TO_VLESS, NO_BACKUP }
    data class Decision(val action: Action, val consecutiveSuccesses: Int = 0)

    fun decide(state: AppState, onBackup: Boolean, previous: Int, checked: Set<String>): Decision {
        val group = state.activeGroup() ?: return Decision(Action.KEEP)
        if (group.qwdttOnly || state.settings.profilesEnabled) return Decision(Action.KEEP)
        if (group.mode == ConnectionMode.VLESS || state.settings.regionProfile == RegionRouteProfile.ALL_DIRECT) {
            if (onBackup) return Decision(Action.RETURN_TO_VLESS)
            return Decision(if (noUsableChannel(state, RoutingChannel.VLESS)) Action.NO_BACKUP else Action.KEEP)
        }
        if (onBackup) {
            val success = routeWorks(state) { it.id in checked && it.failedChecks == 0 && it.available == true }
            val streak = if (success) previous + 1 else 0
            return if (streak >= RECOVERY_CHECKS) Decision(Action.RETURN_TO_VLESS) else Decision(Action.KEEP, streak)
        }
        if (!noUsableChannel(state, RoutingChannel.VLESS)) return Decision(Action.KEEP)
        return Decision(if (state.qwdttConfigs.any { it.groupId == group.id }) Action.START_BACKUP else Action.NO_BACKUP)
    }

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
        return listOf(group?.id.orEmpty(), group?.channelRevision.toString(), group?.qwdttOnly.toString(), group?.useQwdttFallback.toString(), qwdttId, state.settings.toString()) +
            state.routes.filter { it.enabled }.map { "${it.id}:${it.action}:${it.values}:${it.serverId}:${it.groupId}" } +
            state.probeServers().map { server ->
                val available = (!state.settings.autoFailover && !state.settings.profilesEnabled) || server.available != false
                val stickyHealth = if (state.settings.autoFailover && state.settings.stickySessions) {
                    ":${server.latencyMs?.let { it >= 0 } != false}"
                } else ""
                "${server.id}:${server.groupId}:$available:${server.recoveryStreak > 0}:${server.weight}:${server.outbound}$stickyHealth"
            }
    }

    fun needsQwdttForProfiles(state: AppState): Boolean {
        if (!state.settings.profilesEnabled) return false
        return assignedProfiles(state).any { profile ->
            profile.parts.any { it.type == ProfilePartType.QWDTT } || profileOnBackup(state, profile)
        }
    }

    fun requiresQwdtt(state: AppState): Boolean =
        state.activeGroup()?.qwdttOnly == true || needsQwdttForProfiles(state)

    fun usesQwdttAsMainChannel(state: AppState, qwdttActive: Boolean): Boolean =
        state.activeGroup()?.qwdttOnly == true || (qwdttActive && !state.settings.profilesEnabled)

    fun healthCheckDelay(state: AppState, qwdttActive: Boolean): Long =
        when {
            qwdttActive -> RECOVERY_INTERVAL_MS
            needsQwdttForProfiles(state) -> FAILURE_CHECK_INTERVAL_MS
            else -> checkInterval(monitoredServers(state))
        }

    fun noUsableChannel(state: AppState, main: RoutingChannel?): Boolean {
        if (main != RoutingChannel.VLESS || state.settings.profilesEnabled ||
            state.settings.regionProfile == RegionRouteProfile.ALL_DIRECT) return false
        return selectedServers(state).isNotEmpty() && !routeWorks(state) { it.available != false }
    }

    fun shouldStopQwdtt(state: AppState, runningConfigId: String): Boolean {
        val group = state.activeGroup()
        val expected = state.qwdttConfigs.firstOrNull { it.groupId == group?.id }
        if (expected == null || expected.id != runningConfigId) return true
        if (needsQwdttForProfiles(state)) return false
        return group?.qwdttOnly != true && (group?.useQwdttFallback != true || state.settings.profilesEnabled)
    }

    fun checked(server: ServerNode, latency: Int, now: Long, profileBackup: Boolean): ServerNode {
        val (failures, available) = nextState(server.failedChecks, latency >= 0)
        val recovering = profileBackup && (server.available == false || server.recoveryStreak > 0)
        val streak = if (recovering && latency >= 0) (server.recoveryStreak + 1) % RECOVERY_CHECKS else 0
        return server.copy(latencyMs = latency, available = available && !(recovering && latency < 0),
            failedChecks = failures, checkedAt = now, recoveryStreak = streak)
    }
}
