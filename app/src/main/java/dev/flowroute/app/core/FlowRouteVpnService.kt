package dev.flowroute.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import dev.flowroute.app.FlowRouteApp
import dev.flowroute.app.MainActivity
import dev.flowroute.app.R
import dev.flowroute.app.data.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class FlowRouteVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coreMutex = Mutex()
    private var tunnel: ParcelFileDescriptor? = null
    private var activeChannelQwdtt = false
    private var activeTunnelKey = ""
    private var statsJob: kotlinx.coroutines.Job? = null
    private var statsWatchdogJob: kotlinx.coroutines.Job? = null
    private var failoverJob: kotlinx.coroutines.Job? = null
    private var healthJob: kotlinx.coroutines.Job? = null
    private var chainRotationJob: kotlinx.coroutines.Job? = null
    private var fallbackJob: kotlinx.coroutines.Job? = null
    private var strictRecoveryJob: kotlinx.coroutines.Job? = null
    private var recoveryChecks = 0
    private var qwdttFailedChecks = 0
    private var nextFallbackAttemptAt = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLEAR_DNS_CACHE) {
            if (status.value == VpnStatus.CONNECTED) scope.launch { restartCoreForFailover(); log("DNS-кэш очищен") }
            else if (status.value == VpnStatus.BLOCKED) retryStrictProtection()
            else XrayGateway.resetDnsCache()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RETRY) {
            retryStrictProtection()
            return START_STICKY
        }
        if (status.value == VpnStatus.CONNECTING) return START_NOT_STICKY
        if (status.value == VpnStatus.CONNECTED) return START_STICKY
        if (status.value == VpnStatus.BLOCKED) { retryStrictProtection(); return START_STICKY }
        startForegroundNotification(); scope.launch { startTunnel() }; return START_STICKY
    }

    private fun tunnelKey(settings: AppSettings, channel: RoutingChannel): String = listOf(
        settings.ipv6Enabled.toString(),
        settings.appFilterEnabled(channel).toString(),
        settings.appFilterMode(channel).name,
        settings.selectedApps(channel).sorted().joinToString(","),
        settings.profilesEnabled.toString(),
        settings.appProfiles.keys.sorted().joinToString(","),
        dnsServers(settings).joinToString(","),
    ).joinToString("|")

    @Suppress("DEPRECATION") // allNetworks нужен для исключения DNS предыдущего VPN на Android 8–12.
    private fun systemDnsServers(): List<java.net.InetAddress> {
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
        val networks = connectivity.allNetworks.filter { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            capabilities != null &&
                !capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        val active = connectivity.activeNetwork?.takeIf(networks::contains)
        return (if (active != null) listOf(active) else networks).flatMap { network ->
            connectivity.getLinkProperties(network)?.dnsServers.orEmpty()
        }
    }

    private fun dnsServers(settings: AppSettings): List<String> = TunnelDnsPolicy.servers(
        provider = settings.dnsProvider,
        systemServers = if (settings.dnsProvider == dev.flowroute.app.data.DnsProvider.SYSTEM) systemDnsServers() else emptyList(),
        ipv6Enabled = settings.ipv6Enabled,
    )

    private fun createTunnel(state: AppState, qwdttActive: Boolean): ParcelFileDescriptor {
        val settings = state.settings
        val channel = if (qwdttActive) RoutingChannel.QWDTT else RoutingChannel.VLESS
        val builder = Builder().setSession("FlowRoute").setMtu(1500)
            .addAddress("172.19.0.2", 30).addRoute("0.0.0.0", 0)
        dnsServers(settings).forEach(builder::addDnsServer)
        if (settings.ipv6Enabled) builder.addAddress("fdfe:dcba:9876::2", 126).addRoute("::", 0)
        // В одном Builder нельзя смешивать allowed- и disallowed-списки: addAllowedApplication
        // после addDisallowedApplication (и наоборот) бросает UnsupportedOperationException.
        // Поэтому FlowRoute исключается через disallowed только в disallowed-режиме;
        // в allowlist-режиме он идёт мимо туннеля автоматически (не входит в список разрешённых).
        val selectedForFilter = settings.selectedApps(channel)
        val allowList = settings.profilesEnabled ||
            (settings.appFilterEnabled(channel) && settings.appFilterMode(channel) == AppFilterMode.INCLUDE_SELECTED && selectedForFilter.isNotEmpty())
        if (!allowList) builder.addDisallowedApplication(packageName)
        if (settings.profilesEnabled) {
            // Профили: в туннель попадают только приложения с назначенным профилем; остальные идут мимо VPN (дефолтный профиль).
            var allowed = 0
            settings.appProfiles.keys.forEach { app ->
                if (runCatching { builder.addAllowedApplication(app) }.isSuccess) allowed++
            }
            if (allowed == 0) error("Нет установленных приложений с назначенным профилем (назначено: ${settings.appProfiles.size})")
        } else if (settings.appFilterEnabled(channel)) settings.selectedApps(channel).forEach { app ->
            runCatching { when (settings.appFilterMode(channel)) {
                AppFilterMode.EXCLUDE_SELECTED -> builder.addDisallowedApplication(app)
                AppFilterMode.INCLUDE_SELECTED -> builder.addAllowedApplication(app)
            } }
        }
        if (!allowList) ANDROID_AUTO_PACKAGES.forEach { app ->
            if (runCatching { packageManager.getPackageInfo(app, 0) }.isSuccess) runCatching { builder.addDisallowedApplication(app) }
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false).setBlocking(true)
        return builder.establish() ?: error("Android не создал VPN-интерфейс")
    }

    private suspend fun ensureCoreData(settings: AppSettings, channel: RoutingChannel) {
        if (settings.regionProfile(channel).needsRegionalData()) RegionalDataManager.ensure(this)
        if (settings.strategy == BalanceStrategy.GEOIP) RegionalDataManager.ensureGeoIp(this)
    }

    private fun coreAssetPath(settings: AppSettings, channel: RoutingChannel): String? =
        if (settings.regionProfile(channel).needsRegionalData() || settings.strategy == BalanceStrategy.GEOIP) {
            RegionalDataManager.assetDir(this).absolutePath
        } else null

    private suspend fun startTunnel() {
        mutableStatus.value = VpnStatus.CONNECTING; mutableLastError.value = ""
        mutableConnectedAt.value = 0L
        try {
            if (prepare(this) != null) error("Нет разрешения на VPN")
            val store = (application as FlowRouteApp).store
            if (store.state.value.settings.strategy == BalanceStrategy.CHAIN) store.update { current ->
                current.copy(settings = ChainPoolPolicy.resolve(current.settings, current.activeServers()))
            }
            val state = store.state.value
            if (FailoverPolicy.needsQwdttForProfiles(state) && QwdttEngine.activeSocksPort == null) {
                // Профилям нужен канал QWDTT: поднимаем его по конфигу активной группы; при неудаче такое звено будет заблокировано.
                state.activeGroup()?.id?.let { groupId -> runCatching { activateFallback(groupId) } }
            }
            activeChannelQwdtt = FailoverPolicy.usesQwdttAsMainChannel(state, QwdttEngine.activeSocksPort != null)
            val channel = if (activeChannelQwdtt) RoutingChannel.QWDTT else RoutingChannel.VLESS
            ensureCoreData(state.settings, channel)
            tunnel = createTunnel(state, activeChannelQwdtt)
            activeTunnelKey = tunnelKey(state.settings, channel)
            XrayGateway.prepareDns(this, state.settings.dnsProvider)
            if (state.activeGroup()?.qwdttOnly == true && !activateFallback(state.activeGroup()!!.id)) {
                error("Не удалось запустить QWDTT")
            }
            val processUids = if (state.settings.stickySessions || state.settings.profilesEnabled) packageManager.getInstalledApplications(0)
                .filter { it.packageName != packageName }.associate { it.packageName to it.uid } else emptyMap()
            val assetPath = coreAssetPath(state.settings, channel)
            XrayGateway.start(ConfigBuilder.build(state, tunnel!!.fd, processUids, assetPath, QwdttEngine.activeSocksPort)).getOrThrow()
            mutableStatus.value = VpnStatus.CONNECTED
            mutableConnectedAt.value = System.currentTimeMillis()
            mutableTraffic.value = emptyMap(); mutableSpeeds.value = emptyMap(); mutableSamples.value = emptyList()
            log("VPN запущен: ${state.activeServers().count { it.enabled }} серверов, ${state.routes.count { it.enabled }} правил")
            startMonitoringJobs()
        } catch (error: Throwable) {
            val message = error.message ?: "Не удалось запустить VPN"
            (application as FlowRouteApp).store.recordError("VPN", error)
            mutableLastError.value = message; log("Ошибка запуска: $message")
            if (tunnel != null && (application as FlowRouteApp).store.state.value.settings.blockTrafficOnFailure) {
                requestStrictProtection(message)
            } else {
                shutdown(); mutableStatus.value = VpnStatus.ERROR
            }
        }
    }

    private fun startMonitoringJobs() {
        startStatsCollection()
        failoverJob?.cancel()
        healthJob?.cancel()
        chainRotationJob?.cancel()
        failoverJob = scope.launch { watchFailover() }
        healthJob = scope.launch { watchHealth() }
        chainRotationJob = scope.launch { watchChainRotation() }
    }

    private suspend fun watchChainRotation() {
        while (true) {
            delay(kotlin.random.Random.nextLong(3 * 60_000L, 7 * 60_000L))
            val state = (application as FlowRouteApp).store.state.value
            val settings = state.settings
            if (settings.strategy != BalanceStrategy.CHAIN || !settings.chainAutoRotate || status.value != VpnStatus.CONNECTED) continue
            val exitId = settings.chainExitId ?: continue
            val candidates = state.activeServers().filter {
                it.enabled && (!settings.autoFailover || it.available != false)
            }.map { it.id }
            val next = ChainPoolPolicy.rotate(settings.chainEntryIds, candidates, exitId, kotlin.random.Random.Default)
            if (next != settings.chainEntryIds && next.isNotEmpty()) {
                (application as FlowRouteApp).store.update { current ->
                    current.copy(settings = current.settings.copy(chainEntryIds = next))
                }
                log("Цепочка: обновлена часть входов, выход сохранён")
            }
        }
    }

    private suspend fun watchFailover() {
        (application as FlowRouteApp).store.state
            .drop(1)
            .map(FailoverPolicy::coreRouteKey)
            .distinctUntilChanged()
            .collect {
                val state = (application as FlowRouteApp).store.state.value
                val group = state.activeGroup()
                if (group?.qwdttOnly == true && QwdttEngine.activeSocksPort == null) requestFallback(group.id)
                else {
                    if (!state.settings.autoFailover && group?.qwdttOnly != true && !FailoverPolicy.needsQwdttForProfiles(state)) QwdttEngine.stop()
                    restartCoreForFailover()
                }
            }
    }

    private suspend fun restartCoreForFailover() = coreMutex.withLock {
        val activeTunnel = tunnel ?: return@withLock
        if (status.value != VpnStatus.CONNECTED) return@withLock
        statsJob?.cancel(); statsJob = null
        try {
            val state = (application as FlowRouteApp).store.state.value
            val runningQwdttId = QwdttEngine.state.value.configId
            if (QwdttEngine.activeSocksPort != null && FailoverPolicy.shouldStopQwdtt(state, runningQwdttId)) {
                QwdttEngine.stop()
            }
            val qwdttPort = QwdttEngine.activeSocksPort
            if (qwdttPort == null && state.activeGroup()?.qwdttOnly == true) {
                XrayGateway.stop()
                state.activeGroup()?.id?.let(::requestFallback)
                log("QWDTT: ожидание запуска актуальной группы")
                return@withLock
            }
            val qwdttActive = FailoverPolicy.usesQwdttAsMainChannel(state, qwdttPort != null)
            val channel = if (qwdttActive) RoutingChannel.QWDTT else RoutingChannel.VLESS
            ensureCoreData(state.settings, channel)
            XrayGateway.stop()
            val nextTunnelKey = tunnelKey(state.settings, channel)
            val nextTunnel = if (qwdttActive != activeChannelQwdtt || nextTunnelKey != activeTunnelKey) {
                runCatching { activeTunnel.close() }
                createTunnel(state, qwdttActive).also {
                    tunnel = it
                    activeChannelQwdtt = qwdttActive
                    activeTunnelKey = nextTunnelKey
                }
            } else activeTunnel
            XrayGateway.prepareDns(this, state.settings.dnsProvider)
            val processUids = if (state.settings.stickySessions || state.settings.profilesEnabled) packageManager.getInstalledApplications(0)
                .filter { it.packageName != packageName }.associate { it.packageName to it.uid } else emptyMap()
            val assetPath = coreAssetPath(state.settings, channel)
            XrayGateway.start(ConfigBuilder.build(state, nextTunnel.fd, processUids, assetPath, qwdttPort)).getOrThrow()
            log(if (qwdttPort == null) "Failover: маршруты обновлены без перезапуска VPN" else "QWDTT: трафик переведён на резервный канал")
            startStatsCollection()
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            (application as FlowRouteApp).store.recordError("Failover", error)
            mutableLastError.value = error.message ?: "Ошибка переключения сервера"
            log("Ошибка failover: ${mutableLastError.value}")
            if ((application as FlowRouteApp).store.state.value.settings.blockTrafficOnFailure) requestStrictProtection(mutableLastError.value)
            else {
                shutdown()
                mutableStatus.value = VpnStatus.ERROR
            }
        }
    }

    private suspend fun watchHealth() {
        delay(5_000L)
        while (true) {
            if (status.value != VpnStatus.CONNECTED) return
            val store = (application as FlowRouteApp).store
            val state = store.state.value
            val now = System.currentTimeMillis()
            val group = state.activeGroup()
            if (QwdttEngine.activeSocksPort != null) {
                val (failures, responsive) = FailoverPolicy.nextState(qwdttFailedChecks, QwdttEngine.isResponsive())
                qwdttFailedChecks = failures
                if (!responsive) {
                    log("QWDTT: канал не проходит проверку связи, перезапуск")
                    qwdttFailedChecks = 0
                    QwdttEngine.stop()
                    nextFallbackAttemptAt = System.currentTimeMillis() + 5_000L
                    restartCoreForFailover()
                    delay(FailoverPolicy.FAILURE_CHECK_INTERVAL_MS)
                    continue
                }
            } else qwdttFailedChecks = 0
            if (group?.qwdttOnly == true) {
                if (QwdttEngine.activeSocksPort == null && now >= nextFallbackAttemptAt) requestFallback(group.id)
                delay(FailoverPolicy.FAILURE_CHECK_INTERVAL_MS)
                continue
            }
            if (group != null && QwdttEngine.activeSocksPort == null &&
                FailoverPolicy.needsQwdttForProfiles(state) && now >= nextFallbackAttemptAt) {
                requestFallback(group.id)
            }
            val enabled = state.activeServers().filter { it.enabled }
            if (enabled.isNotEmpty()) {
                val probeServers = state.probeServers()
                val delays = XrayGateway.queryActiveLatencies(state)
                val delayById = probeServers.mapIndexed { index, server ->
                    server.id to (delays.getOrNull(index) ?: -1)
                }.toMap()
                store.update { current -> current.copy(servers = current.servers.map { server ->
                    if (enabled.none { it.id == server.id }) return@map server
                    val delayMs = delayById[server.id] ?: -1
                    val (failures, available) = FailoverPolicy.nextState(server.failedChecks, delayMs >= 0)
                    server.copy(latencyMs = delayMs, available = available, failedChecks = failures, checkedAt = now)
                }) }
                store.recordHealth(enabled.map { server -> HealthSample(server.id, now, delayById[server.id] ?: -1) })

                val updated = store.state.value
                val updatedGroup = updated.activeGroup()
                val config = updated.qwdttConfigs.firstOrNull { it.groupId == updatedGroup?.id }
                val healthy = updated.activeServers().filter { it.enabled && it.available != false }
                val allUnavailable = enabled.isNotEmpty() && healthy.isEmpty()
                if (updated.settings.autoFailover && updatedGroup?.useQwdttFallback == true && config != null && allUnavailable && QwdttEngine.activeSocksPort == null) {
                    recoveryChecks = 0
                    if (now >= nextFallbackAttemptAt) requestFallback(updatedGroup.id)
                } else if (QwdttEngine.activeSocksPort != null && healthy.isNotEmpty() && !FailoverPolicy.needsQwdttForProfiles(updated)) {
                    recoveryChecks += 1
                    if (recoveryChecks >= 3) {
                        recoveryChecks = 0
                        QwdttEngine.stop()
                        restartCoreForFailover()
                        log("QWDTT: VLESS восстановлены, резерв остановлен")
                    }
                } else {
                    recoveryChecks = 0
                    if (allUnavailable && QwdttEngine.activeSocksPort == null) {
                        requestStrictProtection("Все VLESS-серверы недоступны, резерв QWDTT не настроен")
                    }
                }
            }
            delay(FailoverPolicy.healthCheckDelay(store.state.value, QwdttEngine.activeSocksPort != null))
        }
    }

    private fun requestFallback(groupId: String) {
        if (fallbackJob?.isActive == true || status.value != VpnStatus.CONNECTED) return
        fallbackJob = scope.launch { activateFallback(groupId) }
    }

    private suspend fun activateFallback(groupId: String): Boolean {
        val state = (application as FlowRouteApp).store.state.value
        val config = state.qwdttConfigs.firstOrNull { it.groupId == groupId } ?: return false
        val only = state.groups.firstOrNull { it.id == groupId }?.qwdttOnly == true
        log(if (only) "QWDTT: запуск основного канала" else "QWDTT: все VLESS недоступны, начинаем проверки резерва")
        var started = false
        QwdttEngine.start(this, config,
            log = ::log,
            onError = { (application as FlowRouteApp).store.recordError("QWDTT", it) },
            onDisconnected = { message ->
                log(message)
                scope.launch {
                    if (status.value != VpnStatus.CONNECTED) return@launch
                    val group = (application as FlowRouteApp).store.state.value.activeGroup()
                    if (group?.qwdttOnly == true && group.id == groupId) {
                        delay(5_000L)
                        val currentGroup = (application as FlowRouteApp).store.state.value.activeGroup()
                        if (status.value == VpnStatus.CONNECTED && currentGroup?.qwdttOnly == true && currentGroup.id == groupId && QwdttEngine.activeSocksPort == null) {
                            requestFallback(groupId)
                        }
                    } else restartCoreForFailover()
                }
            },
        ).onSuccess {
            started = true
            nextFallbackAttemptAt = 0L
            if (status.value == VpnStatus.CONNECTED) restartCoreForFailover()
        }.onFailure {
            nextFallbackAttemptAt = System.currentTimeMillis() + 60_000L
            val reason = "QWDTT: ${it.message ?: "не удалось запустить канал"}"
            log(reason)
            val current = (application as FlowRouteApp).store.state.value
            val vlessUnavailable = current.activeServers().none { server -> server.enabled && server.available != false }
            if (status.value == VpnStatus.CONNECTED && (only || vlessUnavailable)) requestStrictProtection(reason)
        }
        return started
    }

    private fun requestStrictProtection(reason: String) {
        val settings = (application as FlowRouteApp).store.state.value.settings
        if (!StrictProtectionPolicy.shouldBlock(settings.blockTrafficOnFailure, tunnel != null, true, true)) return
        if (status.value == VpnStatus.BLOCKED || strictRecoveryJob?.isActive == true) return
        scope.launch {
            coreMutex.withLock {
                if (status.value == VpnStatus.BLOCKED || tunnel == null) return@withLock
                failoverJob?.cancel(); failoverJob = null
                healthJob?.cancel(); healthJob = null
                chainRotationJob?.cancel(); chainRotationJob = null
                fallbackJob?.cancel(); fallbackJob = null
                statsWatchdogJob?.cancel(); statsWatchdogJob = null
                statsJob?.cancel(); statsJob = null
                QwdttEngine.stop()
                XrayGateway.stop()
                val activeTunnel = tunnel ?: return@withLock
                try {
                    XrayGateway.start(ConfigBuilder.buildBlocking(activeTunnel.fd)).getOrThrow()
                    mutableLastError.value = reason
                    mutableStatus.value = VpnStatus.BLOCKED
                    mutableConnectedAt.value = 0L
                    mutableTraffic.value = emptyMap(); mutableSpeeds.value = emptyMap(); mutableSamples.value = emptyList()
                    updateNotification()
                    log("Защита: VPN сохранён, трафик заблокирован до восстановления канала")
                    strictRecoveryJob = scope.launch { recoverStrictProtection() }
                } catch (error: Throwable) {
                    (application as FlowRouteApp).store.recordError("StrictProtection", error)
                    log("Защита: не удалось запустить блокировку: ${error.message}")
                    shutdown(); mutableStatus.value = VpnStatus.ERROR
                }
            }
        }
    }

    private fun retryStrictProtection() {
        if (status.value != VpnStatus.BLOCKED) return
        strictRecoveryJob?.cancel()
        strictRecoveryJob = scope.launch { recoverStrictProtection(immediate = true) }
    }

    private suspend fun recoverStrictProtection(immediate: Boolean = false) {
        var attempt = 0
        if (!immediate) delay(StrictProtectionPolicy.retryDelay(attempt))
        while (status.value == VpnStatus.BLOCKED) {
            try {
                coreMutex.withLock {
                    if (status.value != VpnStatus.BLOCKED) return@withLock
                    val activeTunnel = tunnel ?: error("VPN-интерфейс закрыт")
                    val state = (application as FlowRouteApp).store.state.value
                    val group = state.activeGroup() ?: error("Выберите группу")
                    if (FailoverPolicy.requiresQwdtt(state) && QwdttEngine.activeSocksPort == null && !activateFallback(group.id)) {
                        error("QWDTT пока недоступен")
                    }
                    val qwdttPort = QwdttEngine.activeSocksPort
                    val qwdttActive = FailoverPolicy.usesQwdttAsMainChannel(state, qwdttPort != null)
                    val channel = if (qwdttActive) RoutingChannel.QWDTT else RoutingChannel.VLESS
                    ensureCoreData(state.settings, channel)
                    val nextTunnelKey = tunnelKey(state.settings, channel)
                    val nextTunnel = if (StrictProtectionPolicy.shouldRecreateTunnel(
                            activeChannelQwdtt, activeTunnelKey, qwdttActive, nextTunnelKey,
                        )) {
                        // Сначала создаём новый защищённый интерфейс, чтобы не открывать трафик при ошибке Builder.
                        createTunnel(state, qwdttActive).also { replacement ->
                            runCatching { activeTunnel.close() }
                            tunnel = replacement
                            activeChannelQwdtt = qwdttActive
                            activeTunnelKey = nextTunnelKey
                        }
                    } else activeTunnel
                    XrayGateway.prepareDns(this, state.settings.dnsProvider)
                    val processUids = if (state.settings.stickySessions || state.settings.profilesEnabled) packageManager.getInstalledApplications(0)
                        .filter { it.packageName != packageName }.associate { it.packageName to it.uid } else emptyMap()
                    XrayGateway.stop()
                    XrayGateway.start(ConfigBuilder.build(state, nextTunnel.fd, processUids,
                        coreAssetPath(state.settings, channel), qwdttPort)).getOrThrow()
                    val channelRecovered = when {
                        qwdttPort != null -> QwdttEngine.isResponsive()
                        state.settings.regionProfile(channel) == RegionRouteProfile.ALL_DIRECT -> true
                        else -> {
                            val delays = XrayGateway.queryActiveLatencies(state)
                            val probeServers = state.probeServers()
                            state.activeServers().filter { it.enabled }.any { server ->
                                delays.getOrNull(probeServers.indexOfFirst { it.id == server.id })?.let { it >= 0 } == true
                            }
                        }
                    }
                    if (!channelRecovered) error("Каналы ещё не проходят проверку связи")
                    mutableStatus.value = VpnStatus.CONNECTED
                    mutableConnectedAt.value = System.currentTimeMillis()
                    mutableLastError.value = ""
                    updateNotification()
                    log("Защита: соединение восстановлено, обычные маршруты включены")
                    startMonitoringJobs()
                    strictRecoveryJob = null
                    return
                }
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                log("Защита: повторное подключение не удалось: ${error.message}")
                runCatching {
                    XrayGateway.stop()
                    tunnel?.let { XrayGateway.start(ConfigBuilder.buildBlocking(it.fd)).getOrThrow() }
                }
            }
            attempt += 1
            delay(StrictProtectionPolicy.retryDelay(attempt))
        }
    }

    private fun startStatsCollection() {
        lastStatsSuccessAt = System.currentTimeMillis()
        statsJob?.cancel()
        statsJob = scope.launch { collectStats() }
        if (statsWatchdogJob?.isActive == true) return
        statsWatchdogJob = scope.launch {
            while (true) {
                delay(5_000L)
                val statsTimeout = if (FlowRouteApp.appInForeground.value) 10_000L else 45_000L
                if (status.value == VpnStatus.CONNECTED && System.currentTimeMillis() - lastStatsSuccessAt > statsTimeout) {
                    log("Статистика: перезапуск после таймаута")
                    startStatsCollection()
                }
            }
        }
    }

    private suspend fun collectStats() {
        var previous: Map<String, TrafficCounter>? = null
        var previousTime = 0L
        while (true) {
            val now = System.currentTimeMillis()
            XrayGateway.queryTraffic().onSuccess { counters ->
                lastStatsSuccessAt = now
                mutableTraffic.value = counters
                val old = previous
                if (old != null && now > previousTime) {
                    val seconds = (now - previousTime) / 1000.0
                    mutableSpeeds.value = (counters.keys + old.keys).associateWith { tag ->
                        val current = counters[tag] ?: TrafficCounter()
                        val before = old[tag] ?: TrafficCounter()
                        TrafficCounter(
                            uplink = ((current.uplink - before.uplink) / seconds).toLong().coerceAtLeast(0),
                            downlink = ((current.downlink - before.downlink) / seconds).toLong().coerceAtLeast(0),
                        )
                    }
                    val up = ((counters.values.sumOf { it.uplink } - old.values.sumOf { it.uplink }) / seconds).toLong().coerceAtLeast(0)
                    val down = ((counters.values.sumOf { it.downlink } - old.values.sumOf { it.downlink }) / seconds).toLong().coerceAtLeast(0)
                    val sample = TrafficSample(now, counters.values.sumOf { it.total }, up, down)
                    mutableSamples.value = (mutableSamples.value + sample).takeLast(90)
                }
                previous = counters; previousTime = now
            }
            val wasInForeground = FlowRouteApp.appInForeground.value
            kotlinx.coroutines.withTimeoutOrNull(if (wasInForeground) 2_000L else 30_000L) {
                FlowRouteApp.appInForeground.first { it != wasInForeground }
            }
        }
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.vpn_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(): Notification {
        val blocked = status.value == VpnStatus.BLOCKED
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(this, 1, Intent(this, FlowRouteVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val retryIntent = PendingIntent.getService(this, 2, Intent(this, FlowRouteVpnService::class.java).setAction(ACTION_RETRY), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (blocked) "FlowRoute · трафик заблокирован" else getString(R.string.vpn_notification_title))
            .setContentText(if (blocked) "Каналы недоступны. VPN сохранён для защиты трафика" else "Маршрутизация и мониторинг активны")
            .setContentIntent(openIntent).setOngoing(true)
            .addAction(0, if (blocked) "Повторить" else getString(R.string.vpn_stop), if (blocked) retryIntent else stopIntent)
            .apply { if (blocked) addAction(0, getString(R.string.vpn_stop), stopIntent) }
            .build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        if (Build.VERSION.SDK_INT >= 26) android.service.quicksettings.TileService.requestListeningState(this,
            android.content.ComponentName(this, FlowRouteTileService::class.java))
    }

    private fun shutdown() {
        failoverJob?.cancel(); failoverJob = null
        healthJob?.cancel(); healthJob = null
        chainRotationJob?.cancel(); chainRotationJob = null
        fallbackJob?.cancel(); fallbackJob = null
        strictRecoveryJob?.cancel(); strictRecoveryJob = null
        statsWatchdogJob?.cancel(); statsWatchdogJob = null
        statsJob?.cancel(); statsJob = null
        QwdttEngine.stop()
        kotlinx.coroutines.runBlocking(Dispatchers.IO) {
            XrayGateway.stop(); runCatching { tunnel?.close() }; tunnel = null
            mutableConnectedAt.value = 0L
            mutableStatus.value = VpnStatus.DISCONNECTED; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    override fun onRevoke() = shutdown()
    override fun onDestroy() {
        QwdttEngine.stop()
        runCatching { tunnel?.close() }; scope.cancel(); mutableConnectedAt.value = 0L; mutableStatus.value = VpnStatus.DISCONNECTED; super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "vpn"; private const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "dev.flowroute.app.STOP"
        const val ACTION_RETRY = "dev.flowroute.app.RETRY"
        const val ACTION_CLEAR_DNS_CACHE = "dev.flowroute.app.CLEAR_DNS_CACHE"
        private val ANDROID_AUTO_PACKAGES = listOf("com.google.android.projection.gearhead", "com.google.android.gms")
        @Volatile private var lastStatsSuccessAt = 0L
        private val mutableStatus = MutableStateFlow(VpnStatus.DISCONNECTED)
        private val mutableConnectedAt = MutableStateFlow(0L)
        private val mutableLastError = MutableStateFlow("")
        private val mutableTraffic = MutableStateFlow<Map<String, TrafficCounter>>(emptyMap())
        private val mutableSpeeds = MutableStateFlow<Map<String, TrafficCounter>>(emptyMap())
        private val mutableSamples = MutableStateFlow<List<TrafficSample>>(emptyList())
        private val mutableDiagnostics = MutableStateFlow<List<String>>(emptyList())
        val status = mutableStatus.asStateFlow(); val connectedAt = mutableConnectedAt.asStateFlow(); val lastError = mutableLastError.asStateFlow()
        val traffic = mutableTraffic.asStateFlow(); val speeds = mutableSpeeds.asStateFlow(); val samples = mutableSamples.asStateFlow()
        val diagnostics = mutableDiagnostics.asStateFlow()

        private fun log(message: String) {
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            mutableDiagnostics.value = (mutableDiagnostics.value + "$time  $message").takeLast(80)
        }

        fun start(context: Context) = context.startForegroundService(Intent(context, FlowRouteVpnService::class.java)).let { }
        fun stop(context: Context) { context.startService(Intent(context, FlowRouteVpnService::class.java).setAction(ACTION_STOP)) }
        fun retry(context: Context) { context.startService(Intent(context, FlowRouteVpnService::class.java).setAction(ACTION_RETRY)) }
        fun clearDnsCache(context: Context) { context.startService(Intent(context, FlowRouteVpnService::class.java).setAction(ACTION_CLEAR_DNS_CACHE)) }
    }
}
