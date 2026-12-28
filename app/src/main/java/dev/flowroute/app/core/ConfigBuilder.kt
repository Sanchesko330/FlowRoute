package dev.flowroute.app.core

import dev.flowroute.app.data.*
import kotlinx.serialization.json.*

object ConfigBuilder {
    fun build(
        state: AppState,
        tunFd: Int,
        processUids: Map<String, Int> = emptyMap(),
        assetPath: String? = null,
        qwdttPort: Int? = null,
    ): JsonObject {
        // Diagnostic inbounds and XrayGateway use the same stable, cross-group order.
        val enabled = state.probeServers()
        val activeEnabled = state.activeServers().filter { it.enabled }.sortedBy { it.id }
        val qwdttOnly = state.activeGroup()?.qwdttOnly == true
        // В режиме профилей QWDTT может быть только звеном отдельной цепочки.
        // Не превращаем его в общий канал, если основной режим не «только QWDTT».
        val fallback = qwdttPort != null && (!state.settings.profilesEnabled || qwdttOnly)
        val routeProfile = if (fallback) state.settings.qwdttRegionProfile else state.settings.regionProfile
        require(activeEnabled.isNotEmpty() || (qwdttOnly && fallback) || (!fallback && routeProfile == RegionRouteProfile.ALL_DIRECT) || state.settings.profilesEnabled) {
            "Включите VLESS-сервер, настройте QWDTT или выберите режим «Всё напрямую»"
        }
        val chainServers = if (state.settings.strategy == BalanceStrategy.CHAIN && !fallback) {
            val chain = ChainPoolPolicy.resolve(state.settings, activeEnabled)
            val exit = activeEnabled.firstOrNull { it.id == chain.chainExitId }
            require(exit != null) { "Для цепочки нужны минимум два сервера: вход и выход" }
            chain.chainEntryIds.mapNotNull { entryId ->
                val entry = activeEnabled.firstOrNull { it.id == entryId } ?: return@mapNotNull null
                val stream = exit.outbound["streamSettings"]?.jsonObject ?: JsonObject(emptyMap())
                val socketOptions = stream["sockopt"]?.jsonObject ?: JsonObject(emptyMap())
                val chainedStream = JsonObject(stream.toMutableMap().apply {
                    put("sockopt", JsonObject(socketOptions.toMutableMap().apply {
                        put("dialerProxy", JsonPrimitive(entry.tag))
                    }))
                })
                exit.copy(
                    id = "chain-$entryId",
                    name = "${exit.name} ← ${entry.name}",
                    outbound = JsonObject(exit.outbound.toMutableMap().apply { put("streamSettings", chainedStream) }),
                )
            }.also { require(it.isNotEmpty()) { "Выберите хотя бы один вход для цепочки" } }
        } else emptyList()
        val candidates = if (fallback) activeEnabled else when (state.settings.strategy) {
            BalanceStrategy.MANUAL -> {
                val selected = activeEnabled.firstOrNull { it.id == state.settings.manualServerId }
                require(selected != null) { "Выберите сервер для ручного режима" }
                listOf(selected)
            }
            BalanceStrategy.CHAIN -> chainServers
            else -> activeEnabled
        }
        val healthy = candidates.filter { !state.settings.autoFailover || it.available != false }
        val active = if (state.settings.strategy == BalanceStrategy.MANUAL) candidates else healthy.ifEmpty { candidates }
        val tagged = enabled.map { server ->
            JsonObject(server.outbound.toMutableMap().apply { put("tag", JsonPrimitive(server.tag)) })
        } + chainServers.map { server ->
            JsonObject(server.outbound.toMutableMap().apply { put("tag", JsonPrimitive(server.tag)) })
        }

        fun usableMembers(members: List<ServerNode>): List<ServerNode> {
            val available = members.filter { !state.settings.autoFailover || it.available != false }
            return available.ifEmpty { members }
        }

        val balancerPools = linkedMapOf<String, List<ServerNode>>()
        if (active.isNotEmpty()) balancerPools[BALANCER_TAG] = active
        val requestedGroupIds = state.routes.asSequence()
            .filter { it.enabled && it.action == RouteAction.BALANCE }
            .mapNotNull { it.groupId?.takeIf(String::isNotBlank) }
            .toSet()
        if (state.settings.strategy != BalanceStrategy.MANUAL) state.groups.filter { it.id in requestedGroupIds }.forEach { group ->
            val members = enabled.filter { it.groupId == group.id || (it.groupId.isBlank() && it.subscriptionId == group.id) }
            if (members.isNotEmpty()) balancerPools["$GROUP_BALANCER_PREFIX${group.id}"] = usableMembers(members)
        }
        if (state.settings.strategy == BalanceStrategy.GEOIP && !fallback &&
            routeProfile !in setOf(RegionRouteProfile.BLOCKED_VPN, RegionRouteProfile.WHITELIST_VPN, RegionRouteProfile.ALL_DIRECT)) {
            active.filter { GeoIpRouting.normalize(it.exitCountry).isNotEmpty() }
                .groupBy { GeoIpRouting.normalize(it.exitCountry).lowercase() }
                .forEach { (country, members) -> balancerPools["$GEOIP_BALANCER_PREFIX$country"] = members }
        }
        if (state.settings.profilesEnabled) {
            state.settings.profiles.forEach { profile ->
                profile.parts.filter { it.type == ProfilePartType.GROUP }.forEach { part ->
                    val tag = "$GROUP_BALANCER_PREFIX${part.id}"
                    if (!balancerPools.containsKey(tag)) {
                        val members = enabled.filter { it.groupId == part.id || (it.groupId.isBlank() && it.subscriptionId == part.id) }
                        if (members.isNotEmpty()) balancerPools[tag] = usableMembers(members)
                    }
                }
            }
        }
        val balancerTags = mutableMapOf<String?, String>()
        if (balancerPools.containsKey(BALANCER_TAG)) balancerTags[null] = BALANCER_TAG
        state.groups.forEach { group ->
            val tag = "$GROUP_BALANCER_PREFIX${group.id}"
            if (balancerPools.containsKey(tag)) balancerTags[group.id] = tag
        }

        val profilesEnabled = state.settings.profilesEnabled
        val profileOutbounds = mutableListOf<JsonObject>()
        val profileAppRules = mutableListOf<JsonObject>()
        val profilePrivateRules = mutableListOf<JsonObject>()
        if (profilesEnabled) {
            val serverById = enabled.associateBy { it.id }
            fun groupMembers(groupId: String) = enabled.filter {
                it.groupId == groupId || (it.groupId.isBlank() && it.subscriptionId == groupId)
            }
            val wgConfigs = state.settings.wireguardConfigs
            fun configValid(config: WireGuardConfig): Boolean {
                val peer = config.peers.firstOrNull() ?: return false
                return config.secretKey.isNotBlank() && peer.publicKey.isNotBlank() && peer.endpoint.isNotBlank()
            }
            fun wgOutbound(config: WireGuardConfig, tag: String): JsonObject = buildJsonObject {
                put("tag", JsonPrimitive(tag))
                put("protocol", "wireguard")
                put("settings", buildJsonObject {
                    put("secretKey", JsonPrimitive(config.secretKey))
                    if (config.address.isNotBlank()) put("address", JsonArray(listOf(JsonPrimitive(config.address))))
                    val remoteDns = config.dns.filter(::isWireGuardIpLiteral)
                    if (remoteDns.isNotEmpty()) put("remoteDNS", JsonArray(remoteDns.map { JsonPrimitive(it) }))
                    if (config.mtu > 0) put("mtu", JsonPrimitive(config.mtu))
                    if (config.reserved.size == 3) put("reserved", JsonArray(config.reserved.map { JsonPrimitive(it) }))
                    put("peers", JsonArray(listOf(buildJsonObject {
                        val peer = config.peers.first()
                        put("publicKey", JsonPrimitive(peer.publicKey))
                        put("endpoint", JsonPrimitive(peer.endpoint))
                        if (peer.preSharedKey.isNotBlank()) put("preSharedKey", JsonPrimitive(peer.preSharedKey))
                        if (peer.keepAlive > 0) put("keepAlive", JsonPrimitive(peer.keepAlive))
                        val allowedIPs = peer.allowedIPs.filter(::isWireGuardCidr)
                        if (allowedIPs.isNotEmpty()) put("allowedIPs", JsonArray(allowedIPs.map { JsonPrimitive(it) }))
                    })))
                })
            }
            fun partOutbound(part: ProfilePart): JsonObject? = when (part.type) {
                ProfilePartType.SERVER -> serverById[part.id]?.outbound
                ProfilePartType.WIREGUARD -> wgConfigs.firstOrNull { it.id == part.id }
                    ?.takeIf(::configValid)?.let { wgOutbound(it, "wg-${part.id}") }
                else -> null
            }
            val addedOutboundTags = mutableSetOf<String>()
            fun partAvailable(part: ProfilePart): Boolean = when (part.type) {
                ProfilePartType.QWDTT -> qwdttPort != null
                ProfilePartType.SERVER -> serverById[part.id]?.let { !state.settings.autoFailover || it.available != false } == true
                ProfilePartType.WIREGUARD -> wgConfigs.firstOrNull { it.id == part.id }?.let(::configValid) == true
                ProfilePartType.GROUP -> groupMembers(part.id).let { members ->
                    members.isNotEmpty() && (!state.settings.autoFailover || members.any { it.available != false })
                }
            }
            val profileTargets = mutableMapOf<String, Pair<String?, String?>>()
            fun resolveTarget(profileId: String): Pair<String?, String?> {
                profileTargets[profileId]?.let { return it }
                val profile = state.settings.profiles.firstOrNull { it.id == profileId }
                val parts = profile?.parts.orEmpty()
                val result: Pair<String?, String?> = if (profile == null || parts.isEmpty()) {
                    "block" to null
                } else if (FailoverPolicy.profileOnBackup(state, profile)) {
                    (if (qwdttPort != null) QWDDT_TAG else "block") to null
                } else if (parts.any { !partAvailable(it) }) {
                    "block" to null
                } else if (parts.size == 1) {
                    val part = parts[0]
                    when (part.type) {
                        ProfilePartType.QWDTT -> QWDDT_TAG to null
                        ProfilePartType.SERVER -> "proxy-${part.id}" to null
                        ProfilePartType.WIREGUARD -> {
                            val config = wgConfigs.first { it.id == part.id }
                            val tag = "wg-${part.id}"
                            if (addedOutboundTags.add(tag)) profileOutbounds.add(wgOutbound(config, tag))
                            tag to null
                        }
                        ProfilePartType.GROUP -> null to "$GROUP_BALANCER_PREFIX${part.id}"
                    }
                } else if (parts.any { it.type == ProfilePartType.GROUP } ||
                    parts.withIndex().any { (index, part) -> part.type == ProfilePartType.QWDTT && index != 0 }
                ) {
                    // В цепочке v1: группы не поддержаны (dialerProxy требует конкретный outbound), QWDTT только первым звеном.
                    "block" to null
                } else {
                    var prevTag = when (parts[0].type) {
                        ProfilePartType.QWDTT -> QWDDT_TAG
                        ProfilePartType.WIREGUARD -> {
                            val tag = "wg-${parts[0].id}"
                            wgConfigs.firstOrNull { it.id == parts[0].id }?.let { config ->
                                if (addedOutboundTags.add(tag)) profileOutbounds.add(wgOutbound(config, tag))
                            }
                            tag
                        }
                        else -> "proxy-${parts[0].id}"
                    }
                    for (k in 1 until parts.size) {
                        val base = partOutbound(parts[k]) ?: return@resolveTarget "block" to null
                        val stream = base["streamSettings"]?.jsonObject ?: JsonObject(emptyMap())
                        val sockopt = stream["sockopt"]?.jsonObject ?: JsonObject(emptyMap())
                        val chained = JsonObject(stream.toMutableMap().apply {
                            put("sockopt", JsonObject(sockopt.toMutableMap().apply {
                                put("dialerProxy", JsonPrimitive(prevTag))
                            }))
                        })
                        val chainTag = "prof-${profile.id}-${k + 1}"
                        profileOutbounds.add(JsonObject(base.toMutableMap().apply {
                            put("tag", JsonPrimitive(chainTag))
                            put("streamSettings", chained)
                        }))
                        prevTag = chainTag
                    }
                    prevTag to null
                }
                profileTargets[profileId] = result
                return result
            }
            state.settings.appProfiles.forEach { (packageName, profileId) ->
                if (profileId.isBlank()) return@forEach
                val uid = processUids[packageName] ?: return@forEach
                val (outTag, balTag) = resolveTarget(profileId)
                val profile = state.settings.profiles.firstOrNull { it.id == profileId }
                val usesQwdtt = outTag != "block" && (outTag == QWDDT_TAG || profile?.parts?.firstOrNull()?.type == ProfilePartType.QWDTT)
                if (usesQwdtt) {
                    // Как и в основном QWDTT-режиме, не даём YouTube и другим HTTP/3-клиентам
                    // зависнуть на QUIC: UDP/443 отклоняется до общего правила профиля, TCP идёт в туннель.
                    profileAppRules.add(rule(outbound = "block", process = listOf(uid.toString()), port = "443", network = "udp"))
                }
                profileAppRules.add(rule(outbound = outTag, balancer = balTag, process = listOf(uid.toString())))
                if (profile?.tunnelPrivateNetworks == true) {
                    profilePrivateRules.add(rule(outbound = outTag, balancer = balTag, process = listOf(uid.toString()), ip = PRIVATE_NETWORKS))
                }
            }
        }

        val rules = buildJsonArray {
            enabled.forEach { server -> add(rule(outbound = server.tag, inbound = listOf(server.probeTag))) }
            profilePrivateRules.forEach { add(it) }
            add(rule(outbound = "direct", ip = PRIVATE_NETWORKS))
            if (state.settings.dnsProvider != DnsProvider.SYSTEM) {
                add(rule(
                    outbound = "direct",
                    ip = listOf(state.settings.dnsProvider.server.removeSuffix(":53")),
                    port = "53",
                    network = "tcp,udp",
                ))
            }
            add(rule(outbound = "dns-out", port = "53"))
            // Назначенный приложению профиль важнее общих доменных и региональных правил.
            if (profilesEnabled) profileAppRules.forEach { add(it) }
            state.routes.filter { it.enabled }.forEach { item ->
                val fixedServer = item.serverId?.let { id -> enabled.firstOrNull { it.id == id } }
                if (!fallback && item.action == RouteAction.SERVER && fixedServer == null) return@forEach
                val useBalance = item.action == RouteAction.BALANCE && !fallback
                val balanceTag = if (useBalance) balancerTags[item.groupId] ?: balancerTags[null] else null
                val domains = if (item.isIpRule) null else item.values
                val ips = if (item.isIpRule) item.values else null
                if (fallback && item.action != RouteAction.DIRECT && item.action != RouteAction.BLOCK) {
                    add(rule(outbound = "block", domains = domains, ip = ips, port = "443", network = "udp"))
                }
                add(rule(
                    outbound = when {
                        item.action == RouteAction.DIRECT -> "direct"
                        item.action == RouteAction.BLOCK -> "block"
                        fallback -> QWDDT_TAG
                        item.action == RouteAction.SERVER -> fixedServer?.tag
                        useBalance && balanceTag == null -> "direct"
                        else -> null
                    },
                    balancer = balanceTag,
                    domains = domains,
                    ip = ips,
                ))
            }
            when (routeProfile) {
                RegionRouteProfile.BLOCKED_VPN -> {
                    val blockedDomains = listOf("ext:geosite-ru-only.dat:ru-blocked") + TELEGRAM_DOMAINS + YOUTUBE_DOMAINS
                    val blockedIps = listOf("ext:geoip-ru-only.dat:ru-blocked", "ext:geoip-ru-only.dat:re-filter")
                    if (fallback) {
                        add(rule(outbound = "block", domains = blockedDomains, port = "443", network = "udp"))
                        add(rule(outbound = "block", ip = blockedIps, port = "443", network = "udp"))
                    }
                    add(rule(outbound = if (fallback) QWDDT_TAG else null,
                        balancer = if (fallback) null else BALANCER_TAG, domains = blockedDomains))
                    add(rule(outbound = if (fallback) QWDDT_TAG else null,
                        balancer = if (fallback) null else BALANCER_TAG, ip = blockedIps))
                }
                RegionRouteProfile.RU_DIRECT -> {
                    add(rule(outbound = "direct", domains = RUSSIAN_DOMAINS))
                    add(rule(outbound = "direct", ip = listOf("ext:geoip-ru-only.dat:ru-whitelist")))
                }
                RegionRouteProfile.WHITELIST_DIRECT -> add(rule(outbound = "direct", domains = WhitelistPreset.domains))
                RegionRouteProfile.WHITELIST_VPN -> {
                    if (fallback) add(rule(outbound = "block", domains = WhitelistPreset.domains, port = "443", network = "udp"))
                    add(rule(outbound = if (fallback) QWDDT_TAG else null,
                        balancer = if (fallback) null else BALANCER_TAG, domains = WhitelistPreset.domains))
                }
                RegionRouteProfile.ALL_VPN, RegionRouteProfile.ALL_DIRECT -> Unit
            }
            if (state.settings.strategy == BalanceStrategy.GEOIP && !fallback &&
                routeProfile !in setOf(RegionRouteProfile.BLOCKED_VPN, RegionRouteProfile.WHITELIST_VPN, RegionRouteProfile.ALL_DIRECT)) {
                balancerPools.forEach { (tag, _) ->
                    if (tag.startsWith(GEOIP_BALANCER_PREFIX)) {
                        add(rule(balancer = tag, ip = listOf("geoip:${tag.removePrefix(GEOIP_BALANCER_PREFIX)}")))
                    }
                }
            }
            if (state.settings.stickySessions && !profilesEnabled && state.settings.strategy !in setOf(BalanceStrategy.GEOIP, BalanceStrategy.CHAIN) && !fallback &&
                routeProfile !in setOf(RegionRouteProfile.BLOCKED_VPN, RegionRouteProfile.WHITELIST_VPN, RegionRouteProfile.ALL_DIRECT)) {
                val sticky = if (state.settings.autoFailover) {
                    active.filter { server -> server.latencyMs?.let { it >= 0 } != false }
                } else active
                if (sticky.isNotEmpty()) processUids.entries.sortedBy { it.key }.forEach { (packageName, uid) ->
                    val server = sticky[((packageName.hashCode().toLong() and Long.MAX_VALUE) % sticky.size).toInt()]
                    add(rule(outbound = server.tag, process = listOf(uid.toString())))
                }
            }
            if (routeProfile in setOf(RegionRouteProfile.BLOCKED_VPN, RegionRouteProfile.WHITELIST_VPN, RegionRouteProfile.ALL_DIRECT)) add(rule(outbound = "direct", network = "tcp,udp"))
            else {
                if (fallback) add(rule(outbound = "block", port = "443", network = "udp"))
                val hasMainBalancer = balancerPools.containsKey(BALANCER_TAG)
                add(rule(
                    outbound = when {
                        fallback -> QWDDT_TAG
                        !hasMainBalancer -> "direct"
                        else -> null
                    },
                    balancer = if (!fallback && hasMainBalancer) BALANCER_TAG else null,
                    network = "tcp,udp"))
            }
        }
        val probeInbounds = enabled.mapIndexed { index, server -> buildJsonObject {
            put("tag", server.probeTag); put("protocol", "http"); put("listen", "127.0.0.1"); put("port", PROBE_PORT_BASE + index)
            put("settings", buildJsonObject { put("allowTransparent", false) })
        } }
        val qwdttOutbound = if (qwdttPort == null) emptyList() else listOf(buildJsonObject {
            put("tag", QWDDT_TAG); put("protocol", "socks")
            put("settings", buildJsonObject { put("servers", buildJsonArray {
                add(buildJsonObject {
                    put("address", "127.0.0.1"); put("port", qwdttPort)
                    // QWDTT SOCKS5 (things-go/go-socks5) тянет и TCP CONNECT, и UDP ASSOCIATE —
                    // WG-звено цепочки может диалить свой UDP-endpoint через qwdtt-vk.
                    put("udp", true)
                })
            }) })
        })
        return buildJsonObject {
            put("log", buildJsonObject { put("loglevel", "warning") })
            put("env", buildJsonObject {
                put("xray.tun.fd", tunFd.toString())
                if (assetPath != null && (routeProfile.needsRegionalData() || state.settings.strategy == BalanceStrategy.GEOIP)) {
                    put("xray.location.asset", assetPath)
                }
            })
            put("inbounds", JsonArray(listOf(buildJsonObject {
                put("tag", "tun-in"); put("protocol", "tun"); put("port", 0)
                put("settings", buildJsonObject { put("name", "FlowRoute"); put("mtu", 1500) })
                put("sniffing", buildJsonObject {
                    put("enabled", true); put("destOverride", JsonArray(listOf(JsonPrimitive("http"), JsonPrimitive("tls"), JsonPrimitive("quic"))))
                    // Режим профилей: per-app правила матчатся по process/UID. Без routeOnly sniffing
                    // подменяет destination доменом, Android process-finder получает пустой target и
                    // xray-core #7617 роняет все process-правила ("process finder: no destination").
                    if (profilesEnabled) put("routeOnly", true)
                })
            }) + probeInbounds))
            put("outbounds", JsonArray(tagged + profileOutbounds + qwdttOutbound + listOf(
                buildJsonObject { put("tag", "direct"); put("protocol", "freedom") },
                buildJsonObject { put("tag", "block"); put("protocol", "blackhole") },
                buildJsonObject { put("tag", "dns-out"); put("protocol", "dns") },
            )))
            put("stats", buildJsonObject {})
            put("policy", buildJsonObject { put("system", buildJsonObject {
                put("statsOutboundUplink", true); put("statsOutboundDownlink", true)
            }) })
            put("metrics", buildJsonObject { put("listen", "127.0.0.1:49227") })
            put("routing", buildJsonObject {
                put("domainStrategy", "IPIfNonMatch"); put("rules", rules)
                put("balancers", JsonArray(balancerPools.map { (tag, members) ->
                    buildJsonObject {
                        put("tag", tag); put("selector", JsonArray(members.map { JsonPrimitive(it.tag) })); put("fallbackTag", members.first().tag)
                        put("strategy", buildJsonObject {
                            put("type", state.settings.strategy.wireName)
                            if (state.settings.strategy == BalanceStrategy.LEAST_LOAD) put("settings", buildJsonObject {
                                put("expected", members.size)
                                put("costs", JsonArray(members.map { buildJsonObject {
                                    put("regexp", false); put("match", it.tag); put("value", it.weight.coerceIn(1, 10))
                                } }))
                            })
                        })
                    }
                }))
            })
            put("observatory", buildJsonObject {
                put("subjectSelector", JsonArray(balancerPools.values.flatten().map { JsonPrimitive(it.tag) }.distinct()))
                put("probeURL", "https://cp.cloudflare.com/"); put("probeInterval", "1m"); put("enableConcurrency", true)
            })
        }
    }

    fun buildBlocking(tunFd: Int): JsonObject = buildJsonObject {
        put("log", buildJsonObject { put("loglevel", "warning") })
        put("env", buildJsonObject { put("xray.tun.fd", tunFd.toString()) })
        put("inbounds", JsonArray(listOf(buildJsonObject {
            put("tag", "tun-in"); put("protocol", "tun"); put("port", 0)
            put("settings", buildJsonObject { put("name", "FlowRoute"); put("mtu", 1500) })
            put("sniffing", buildJsonObject {
                put("enabled", true)
                put("destOverride", JsonArray(listOf(JsonPrimitive("http"), JsonPrimitive("tls"), JsonPrimitive("quic"))))
            })
        })))
        put("outbounds", JsonArray(listOf(
            buildJsonObject { put("tag", "block"); put("protocol", "blackhole") },
        )))
        put("routing", buildJsonObject {
            put("domainStrategy", "AsIs")
            put("rules", JsonArray(listOf(rule(outbound = "block", network = "tcp,udp"))))
        })
    }

    private fun rule(outbound: String? = null, balancer: String? = null, domains: List<String>? = null,
        ip: List<String>? = null, port: String? = null, network: String? = null,
        inbound: List<String>? = null, process: List<String>? = null) = buildJsonObject {
        put("type", "field")
        outbound?.let { put("outboundTag", it) }; balancer?.let { put("balancerTag", it) }
        domains?.let { put("domain", JsonArray(it.map(::JsonPrimitive))) }; ip?.let { put("ip", JsonArray(it.map(::JsonPrimitive))) }
        port?.let { put("port", it) }; network?.let { put("network", it) }
        inbound?.let { put("inboundTag", JsonArray(it.map(::JsonPrimitive))) }
        process?.let { put("process", JsonArray(it.map(::JsonPrimitive))) }
    }

    val ServerNode.tag: String get() = "proxy-$id"
    val ServerNode.probeTag: String get() = "probe-$id"
    const val PROBE_PORT_BASE = 49300
    const val QWDDT_TAG = "qwdtt-vk"
    private const val BALANCER_TAG = "flow-balance"
    private const val GROUP_BALANCER_PREFIX = "flow-group-"
    private const val GEOIP_BALANCER_PREFIX = "flow-geoip-"
    private val PRIVATE_NETWORKS = listOf("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
        "169.254.0.0/16", "172.16.0.0/12", "192.168.0.0/16", "::1/128", "fc00::/7", "fe80::/10")
    private val TELEGRAM_DOMAINS = listOf(
        "domain:telegram.org", "domain:telegram.me", "domain:t.me", "domain:tdesktop.com",
        "domain:telesco.pe", "domain:telegram.dog", "domain:cdn-telegram.org",
    )
    private val YOUTUBE_DOMAINS = listOf(
        "domain:youtube.com", "domain:youtu.be", "domain:googlevideo.com",
        "domain:ytimg.com", "domain:ggpht.com", "domain:youtube-nocookie.com",
    )
    private val RUSSIAN_DOMAINS = listOf(
        "domain:ru", "domain:рф", "domain:su", "domain:yandex.com", "domain:yandex.net", "domain:yastatic.net",
        "domain:vk.com", "domain:vk.ru", "domain:vkuseraudio.net", "domain:vkvideo.ru", "domain:mail.ru",
        "domain:ok.ru", "domain:odnoklassniki.ru", "domain:sberbank.ru", "domain:sber.ru", "domain:tinkoff.ru",
        "domain:tbank.ru", "domain:alfabank.ru", "domain:vtb.ru", "domain:gosuslugi.ru", "domain:mos.ru",
        "domain:avito.ru", "domain:wildberries.ru", "domain:wb.ru", "domain:ozon.ru", "domain:lamoda.ru",
        "domain:rutube.ru", "domain:kinopoisk.ru", "domain:ivi.ru", "domain:okko.tv", "domain:smotreshka.tv",
    )
}
