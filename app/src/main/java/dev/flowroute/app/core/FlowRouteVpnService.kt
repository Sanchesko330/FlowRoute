package dev.flowroute.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ConnectivityManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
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
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.coroutineScope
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
    @Volatile private var fallbackJob: kotlinx.coroutines.Job? = null
    private var strictRecoveryJob: kotlinx.coroutines.Job? = null
    private val networkChanges = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var routesVersion = 0L
    private var recoveryChecks = 0
    private var qwdttFailedChecks = 0
    @Volatile private var deniedConfigId: String? = null
    @Volatile private var nextFallbackAttemptAt = 0L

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
            (settings.appFilterEnabled(channel) && settings.appFilterMode(channel) == AppFilterMode.INCLUDE_SELECTED)
        if (allowList) {
            val packages = if (settings.profilesEnabled) settings.appProfiles.keys else selectedForFilter
            val allowed = packages.count { app ->
                app != packageName && runCatching { builder.addAllowedApplication(app) }.isSuccess
            }
            require(allowed > 0) {
                if (settings.profilesEnabled) "Назначьте профиль установленному приложению"
                else "Выберите хотя бы одно установленное приложение для ${channel.title}"
            }
        } else {
            builder.addDisallowedApplication(packageName)
            if (settings.appFilterEnabled(channel)) selectedForFilter.forEach { app ->
                runCatching { builder.addDisallowedApplication(app) }
            }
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
            val state = prepareSelectedChannel(store)
            val channel = if (activeChannelQwdtt) RoutingChannel.QWDTT else RoutingChannel.VLESS
            val processUids = if (state.settings.stickySessions || state.settings.profilesEnabled) packageManager.getInstalledApplications(0)
                .filter { it.packageName != packageName }.associate { it.packageName to it.uid } else emptyMap()
            val assetPath = coreAssetPath(state.settings, channel)
            XrayGateway.start(ConfigBuilder.build(state, tunnel!!.fd, processUids, assetPath, QwdttEngine.activeSocksPort)).getOrThrow()
            recordSwitch("VPN запущен · ${channel.title}")
            mutableMainChannel.value = channel
            mutableStatus.value = VpnStatus.CONNECTED
            mutableConnectedAt.value = System.currentTimeMillis()
            mutableTraffic.value = emptyMap(); mutableSpeeds.value = emptyMap(); mutableSamples.value = emptyList()
            log("VPN запущен: ${state.activeServers().count { it.enabled }} серверов, ${state.routes.count { it.enabled }} правил")
            updateNotification()
            startMonitoringJobs(state)
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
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

    private suspend fun prepareSelectedChannel(store: StateStore): AppState {
        while (true) {
            val state = store.state.value
            val group = state.activeGroup()
            val only = group?.qwdttOnly == true
            val channel = if (only) RoutingChannel.QWDTT else RoutingChannel.VLESS
            ensureCoreData(state.settings, channel)
            fun changed(next: AppState): Boolean {
                val current = next.activeGroup()
                return current?.id != group?.id || current?.qwdttOnly != group?.qwdttOnly
            }
            if (changed(store.state.value)) continue
            val previousTunnel = tunnel
            tunnel = createTunnel(state, only)
            previousTunnel?.close()
            activeChannelQwdtt = only
            activeTunnelKey = tunnelKey(state.settings, channel)
            XrayGateway.prepareDns(this, state.settings.dnsProvider)
            if (group == null || !FailoverPolicy.requiresQwdtt(state)) return state

            // Do not wait for the full native startup timeout when another mode is selected.
            val started = coroutineScope {
                val connection = async { activateFallback(group.id) }
                val newSelection = async { store.state.first(::changed) }
                try {
                    select<Boolean?> {
                        connection.onAwait { it }
                        newSelection.onAwait { null }
                    }
                } finally {
                    connection.cancel()
                    newSelection.cancel()
                }
            }
            if (started == null || changed(store.state.value)) {
                QwdttEngine.stop()
                continue
            }
            if (!started && only) error(QwdttEngine.state.value.detail)
            return state
        }
    }

    private fun startMonitoringJobs(state: AppState) {
        startStatsCollection()
        failoverJob?.cancel()
        healthJob?.cancel()
        chainRotationJob?.cancel()
        failoverJob = scope.launch { watchFailover(state) }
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

    private suspend fun watchFailover(initial: AppState) {
        var previous = initial.activeGroup()
        (application as FlowRouteApp).store.state
            .onStart { emit(initial) }
            .distinctUntilChangedBy(FailoverPolicy::coreRouteKey)
            .drop(1)
            .collect { state ->
                val group = state.activeGroup()
                val selectionChanged = group?.id != previous?.id || group?.channelRevision != previous?.channelRevision ||
                    group?.qwdttOnly != previous?.qwdttOnly
                previous = group
                val returnToVless = group?.qwdttOnly != true && !FailoverPolicy.needsQwdttForProfiles(state) &&
                    (selectionChanged || group?.mode != ConnectionMode.AUTO || state.settings.profilesEnabled)
                if (selectionChanged) {
                    networkChanges.trySend(Unit)
                    deniedConfigId = null
                    nextFallbackAttemptAt = 0L
                    recoveryChecks = 0
                    recordSwitch("Выбран режим · ${group?.mode?.title ?: "VLESS"}")
                }
                if (returnToVless) {
                    fallbackJob?.cancelAndJoin()
                    fallbackJob = null
                    recoveryChecks = 0
                }
                if (group?.qwdttOnly == true && QwdttEngine.activeSocksPort == null) requestFallback(group.id)
                else restartCoreForFailover(returnToVless)
            }
    }

    private suspend fun restartCoreForFailover(forceVless: Boolean = false) = coreMutex.withLock {
        val activeTunnel = tunnel ?: return@withLock
        if (status.value != VpnStatus.CONNECTED) return@withLock
        routesVersion++
        statsJob?.cancel(); statsJob = null
        mutableSpeeds.value = emptyMap()
        try {
            val state = (application as FlowRouteApp).store.state.value
            if (forceVless && !FailoverPolicy.requiresQwdtt(state)) QwdttEngine.stop()
            val runningQwdttId = QwdttEngine.state.value.configId
            if (QwdttEngine.activeSocksPort != null && FailoverPolicy.shouldStopQwdtt(state, runningQwdttId)) {
                QwdttEngine.stop()
            }
            val qwdttPort = QwdttEngine.activeSocksPort
            if (qwdttPort == null && state.activeGroup()?.qwdttOnly == true) {
                XrayGateway.stop()
                mutableMainChannel.value = null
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
                createTunnel(state, qwdttActive).also {
                    runCatching { activeTunnel.close() }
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
            if (mutableMainChannel.value != channel) {
                recordSwitch("Активный канал · ${channel.title}")
                mutableQwdttLatency.value = null
            }
            mutableMainChannel.value = channel
            mutableLastError.value = ""
            updateNotification()
            log("Маршруты обновлены · ${channel.title}")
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
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { networkChanges.trySend(Unit) }
            override fun onLost(network: Network) { networkChanges.trySend(Unit) }
        }
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { log("Проверка сети по таймеру") }
        var wait = FailoverPolicy.FAILURE_CHECK_INTERVAL_MS
        try {
            while (status.value == VpnStatus.CONNECTED) {
                val changed = withTimeoutOrNull(wait) { networkChanges.receive() } != null
                if (changed) {
                    delay(600)
                    networkChanges.tryReceive()
                    recoveryChecks = 0
                }
                if (status.value != VpnStatus.CONNECTED) break
                wait = checkChannels(changed)
            }
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    private suspend fun checkChannels(networkChanged: Boolean): Long {
        val store = (application as FlowRouteApp).store
        val state = store.state.value
        val version = routesVersion
        val group = state.activeGroup()
        val running = QwdttEngine.activeSocksPort != null
        val retry = FailoverPolicy.FAILURE_CHECK_INTERVAL_MS
        if (running) {
            val latency = QwdttEngine.measureLatency()
            if (routesVersion != version || QwdttEngine.activeSocksPort == null) return retry
            mutableQwdttLatency.value = latency.takeIf { it >= 0 }
            val (failures, responsive) = FailoverPolicy.nextState(qwdttFailedChecks, latency >= 0)
            qwdttFailedChecks = failures
            if (!responsive) {
                recordSwitch("QWDTT не отвечает")
                qwdttFailedChecks = 0
                QwdttEngine.stop()
                nextFallbackAttemptAt = System.currentTimeMillis() + retry
                restartCoreForFailover()
                return retry
            }
        } else {
            qwdttFailedChecks = 0
            mutableQwdttLatency.value = null
        }
        if (group?.qwdttOnly == true) {
            if (!running && System.currentTimeMillis() >= nextFallbackAttemptAt) requestFallback(group.id)
            return if (running && qwdttFailedChecks == 0) FailoverPolicy.STABLE_CHECK_INTERVAL_MS else retry
        }
        val monitored = FailoverPolicy.monitoredServers(state)
        val now = System.currentTimeMillis()
        // Recent inbound traffic lets a healthy connection skip one routine probe.
        val ids = monitored.filter { server ->
            networkChanged || running || server.available != true || server.failedChecks > 0 ||
                now - server.checkedAt !in 0L..59_999L ||
                (speeds.value["proxy-${server.id}"]?.downlink ?: 0L) < 1024L
        }.mapTo(mutableSetOf()) { it.id }
        if (ids.isNotEmpty()) {
            mutableChecking.value = ids
            val delays = try { XrayGateway.queryActiveLatencies(state, ids) } finally { mutableChecking.value = emptySet() }
            if (routesVersion != version || coreMutex.isLocked ||
                FailoverPolicy.coreRouteKey(store.state.value) != FailoverPolicy.coreRouteKey(state)) return retry
            val byId = state.probeServers().mapIndexed { i, server -> server.id to delays[i] }.toMap()
            store.update { current -> current.copy(servers = current.servers.map { server ->
                if (server.id !in ids) server else FailoverPolicy.checked(server, byId.getValue(server.id), now,
                    state.settings.profilesEnabled && running)
            }) }
            store.recordHealth(ids.map { HealthSample(it, now, byId.getValue(it)) })
        }
        val updated = store.state.value
        if (updated.activeGroup() != group) return retry
        val active = QwdttEngine.activeSocksPort != null
        if (!active && !updated.settings.profilesEnabled && fallbackJob?.isActive == true &&
            FailoverPolicy.routeWorks(updated) { it.id in ids && it.failedChecks == 0 && it.available == true }) {
            fallbackJob?.cancelAndJoin()
            recordSwitch("Резерв больше не нужен")
        }
        if (updated.settings.profilesEnabled) {
            val needsBackup = FailoverPolicy.needsQwdttForProfiles(updated)
            if (needsBackup && !active && group != null && System.currentTimeMillis() >= nextFallbackAttemptAt)
                requestFallback(group.id)
        } else if (group != null) {
            val unavailable = FailoverPolicy.noUsableChannel(updated, RoutingChannel.VLESS)
            if (unavailable != FailoverPolicy.noUsableChannel(state, RoutingChannel.VLESS)) {
                recordSwitch(if (unavailable) "Маршрут VLESS недоступен" else "VLESS снова отвечает")
                updateNotification()
            }
            if (active == running) {
                val decision = FailoverPolicy.decide(updated, active, recoveryChecks, ids)
                recoveryChecks = decision.consecutiveSuccesses
                when (decision.action) {
                    FailoverPolicy.Action.RETURN_TO_VLESS -> restartCoreForFailover(forceVless = true)
                    FailoverPolicy.Action.START_BACKUP -> if (System.currentTimeMillis() >= nextFallbackAttemptAt) requestFallback(group.id)
                    FailoverPolicy.Action.NO_BACKUP -> requestStrictProtection("Маршрут VLESS недоступен, резерв выключен")
                    FailoverPolicy.Action.KEEP -> Unit
                }
            }
        }
        return if (qwdttFailedChecks > 0) retry
            else FailoverPolicy.healthCheckDelay(updated, QwdttEngine.activeSocksPort != null)
    }

    private fun requestFallback(groupId: String) {
        if (fallbackJob?.isActive == true || status.value != VpnStatus.CONNECTED) return
        val config = (application as FlowRouteApp).store.state.value.qwdttConfigs.firstOrNull { it.groupId == groupId } ?: return
        if (config.id == deniedConfigId) return
        fallbackJob = scope.launch {
            val state = (application as FlowRouteApp).store.state.value
            if (state.activeGroup()?.id != groupId || (!FailoverPolicy.requiresQwdtt(state) &&
                (state.activeGroup()?.mode != ConnectionMode.AUTO || state.settings.profilesEnabled))) return@launch
            recoveryChecks = 0
            recordSwitch("Подключаем QWDTT")
            activateFallback(groupId)
        }
    }

    private suspend fun activateFallback(groupId: String): Boolean {
        val state = (application as FlowRouteApp).store.state.value
        val config = state.qwdttConfigs.firstOrNull { it.groupId == groupId } ?: return false
        if (deniedConfigId == config.id) return false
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
            if (status.value == VpnStatus.CONNECTED) {
                restartCoreForFailover()
                if (state.settings.profilesEnabled) recordSwitch("QWDTT доступен для профилей")
            }
        }.onFailure {
            if (it is QwdttAccessDenied) deniedConfigId = config.id
            nextFallbackAttemptAt = System.currentTimeMillis() + 60_000L
            val reason = "QWDTT: ${it.message ?: "не удалось запустить канал"}"
            log(reason)
            val current = (application as FlowRouteApp).store.state.value
            recordSwitch(if (it is QwdttAccessDenied) it.message.orEmpty() else "QWDTT не подключён")
            val vlessUnavailable = FailoverPolicy.noUsableChannel(current, RoutingChannel.VLESS)
            if (status.value == VpnStatus.CONNECTED && (only || vlessUnavailable)) {
                updateNotification()
                requestStrictProtection(reason)
            }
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
                    mutableMainChannel.value = null
                    recordSwitch("Защита заблокировала трафик VPN")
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
                    if (QwdttEngine.activeSocksPort != null && FailoverPolicy.shouldStopQwdtt(state, QwdttEngine.state.value.configId)) {
                        QwdttEngine.stop()
                    }
                    val autoBackup = group.mode == ConnectionMode.AUTO && !state.settings.profilesEnabled &&
                        FailoverPolicy.noUsableChannel(state, RoutingChannel.VLESS) &&
                        System.currentTimeMillis() >= nextFallbackAttemptAt
                    if ((FailoverPolicy.requiresQwdtt(state) || autoBackup) && QwdttEngine.activeSocksPort == null &&
                        !activateFallback(group.id) && !autoBackup) {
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
                            FailoverPolicy.routeWorks(state) { server ->
                                delays.getOrNull(probeServers.indexOfFirst { it.id == server.id })?.let { it >= 0 } == true
                            }
                        }
                    }
                    if (!channelRecovered) error("Каналы ещё не проходят проверку связи")
                    recordSwitch("Связь восстановлена · ${channel.title}")
                    mutableMainChannel.value = channel
                    mutableStatus.value = VpnStatus.CONNECTED
                    mutableConnectedAt.value = System.currentTimeMillis()
                    mutableLastError.value = ""
                    updateNotification()
                    log("Защита: соединение восстановлено, обычные маршруты включены")
                    startMonitoringJobs(state)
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
        val noChannel = status.value == VpnStatus.CONNECTED &&
            (FailoverPolicy.noUsableChannel((application as FlowRouteApp).store.state.value, mainChannel.value) ||
                (mainChannel.value == RoutingChannel.QWDTT && QwdttEngine.activeSocksPort == null))
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(this, 1, Intent(this, FlowRouteVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val retryIntent = PendingIntent.getService(this, 2, Intent(this, FlowRouteVpnService::class.java).setAction(ACTION_RETRY), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(when {
                blocked -> "FlowRoute · трафик заблокирован"
                noChannel -> "FlowRoute · нет связи"
                else -> getString(R.string.vpn_notification_title)
            })
            .setContentText(when {
                blocked -> "Каналы недоступны. VPN сохранён для защиты трафика"
                noChannel -> "VPN включён, канал недоступен"
                else -> "Маршрутизация и мониторинг активны"
            })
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
        if (mutableMainChannel.value != null) recordSwitch("VPN остановлен")
        mutableQwdttLatency.value = null
        mutableMainChannel.value = null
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
        mutableMainChannel.value = null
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
        private val mutableSwitches = MutableStateFlow<List<String>>(emptyList())
        val switches = mutableSwitches.asStateFlow()
        private val mutableQwdttLatency = MutableStateFlow<Int?>(null)
        val qwdttLatency = mutableQwdttLatency.asStateFlow()
        private val mutableChecking = MutableStateFlow<Set<String>>(emptySet())
        val checking = mutableChecking.asStateFlow()

        private fun recordSwitch(message: String) {
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            mutableSwitches.update { (it + "$time  $message").takeLast(50) }
        }

        private val mutableMainChannel = MutableStateFlow<RoutingChannel?>(null)
        val mainChannel = mutableMainChannel.asStateFlow()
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
