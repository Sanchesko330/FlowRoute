package dev.flowroute.app

import dev.flowroute.app.core.ConfigBuilder
import dev.flowroute.app.data.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBuilderTest {
    private fun server(id: String, enabled: Boolean = true) = ServerNode(
        id = id,
        subscriptionId = "sub",
        groupId = "g",
        name = id,
        host = "$id.example.com",
        port = 443,
        enabled = enabled,
        outbound = buildJsonObject {
            put("protocol", "vless")
            put("settings", buildJsonObject {
                put("vnext", buildJsonArray {
                    add(buildJsonObject {
                        put("address", "$id.example.com")
                        put("port", 443)
                        put("users", buildJsonArray {
                            add(buildJsonObject {
                                put("id", "00000000-0000-0000-0000-000000000000")
                                put("encryption", "none")
                            })
                        })
                    })
                })
            })
        },
    )

    private fun testState(
        servers: List<ServerNode> = emptyList(),
        routes: List<RouteRule> = emptyList(),
        settings: AppSettings = AppSettings(),
    ) = AppState(
        groups = listOf(ServerGroup("g", "Test")),
        selectedGroupId = "g",
        servers = servers,
        routes = routes,
        settings = settings,
    )

    @Test
    fun `all enabled servers join balancer and receive fd`() {
        val state = testState(servers = listOf(server("a"), server("b"), server("off", false)))
        val config = ConfigBuilder.build(state, 17)
        assertEquals("17", config.getValue("env").jsonObject.getValue("xray.tun.fd").jsonPrimitive.content)
        val balancer = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }.single { it["tag"]?.jsonPrimitive?.content == "flow-balance" }
        assertEquals(listOf("proxy-a", "proxy-b"), balancer.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(5, config.getValue("outbounds").jsonArray.size)
        assertEquals("127.0.0.1:49227", config.getValue("metrics").jsonObject.getValue("listen").jsonPrimitive.content)
        assertTrue(config.getValue("policy").jsonObject.getValue("system").jsonObject.getValue("statsOutboundUplink").jsonPrimitive.boolean)
        assertTrue(config.getValue("policy").jsonObject.getValue("system").jsonObject.getValue("statsOutboundDownlink").jsonPrimitive.boolean)
    }

    @Test
    fun `custom route precedes catch all`() {
        val route = RouteRule("r", "Bank", listOf("domain:bank.example"), action = RouteAction.DIRECT)
        val config = ConfigBuilder.build(testState(servers = listOf(server("a")), routes = listOf(route)), 1)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray
        val custom = rules.single { it.jsonObject["domain"]?.jsonArray?.contains(JsonPrimitive("domain:bank.example")) == true }.jsonObject
        assertEquals("direct", custom.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.last().jsonObject.containsKey("balancerTag"))
        assertEquals("tcp,udp", rules.last().jsonObject.getValue("network").jsonPrimitive.content)
    }

    @Test
    fun `manual strategy uses only selected server even when it failed`() {
        val state = testState(
            servers = listOf(server("a"), server("b").copy(available = false)),
            settings = AppSettings(strategy = BalanceStrategy.MANUAL, manualServerId = "b"),
        )
        val balancer = ConfigBuilder.build(state, 1)
            .getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "flow-balance" }
        assertEquals(listOf("proxy-b"), balancer.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `geoip strategy routes matching country and keeps main fallback`() {
        val state = testState(
            servers = listOf(
                server("a").copy(exitCountry = "DE"),
                server("b").copy(exitCountry = "NL"),
                server("c").copy(exitCountry = "de"),
            ),
            settings = AppSettings(strategy = BalanceStrategy.GEOIP),
        )
        val config = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123), assetPath = "/data/geodata")
        val balancers = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }
        val german = balancers.single { it["tag"]?.jsonPrimitive?.content == "flow-geoip-de" }
        assertEquals(listOf("proxy-a", "proxy-c"), german.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val germanRule = rules.single { it["ip"]?.jsonArray?.contains(JsonPrimitive("geoip:de")) == true }
        assertEquals("flow-geoip-de", germanRule.getValue("balancerTag").jsonPrimitive.content)
        assertTrue(rules.none { it["process"] != null })
        assertEquals("flow-balance", rules.last().getValue("balancerTag").jsonPrimitive.content)
    }

    @Test
    fun `russian direct has priority over geoip country pool`() {
        val state = testState(
            servers = listOf(server("ru-exit").copy(exitCountry = "RU"), server("de-exit").copy(exitCountry = "DE")),
            settings = AppSettings(strategy = BalanceStrategy.GEOIP, regionProfile = RegionRouteProfile.RU_DIRECT),
        )
        val config = ConfigBuilder.build(state, 1, assetPath = "/data/geodata")
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val direct = rules.indexOfFirst {
            it["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                it["ip"]?.jsonArray?.contains(JsonPrimitive("ext:geoip-ru-only.dat:ru-whitelist")) == true
        }
        val geoIp = rules.indexOfFirst { it["balancerTag"]?.jsonPrimitive?.content == "flow-geoip-ru" }
        assertTrue(direct in 0 until geoIp)
        assertEquals("/data/geodata", config.getValue("env").jsonObject.getValue("xray.location.asset").jsonPrimitive.content)
    }

    @Test
    fun `direct catch all disables geoip routing`() {
        val state = testState(
            servers = listOf(server("de-exit").copy(exitCountry = "DE")),
            settings = AppSettings(strategy = BalanceStrategy.GEOIP, regionProfile = RegionRouteProfile.ALL_DIRECT),
        )
        val config = ConfigBuilder.build(state, 1, assetPath = "/data/geodata")
        val routing = config.getValue("routing").jsonObject
        assertTrue(routing.getValue("rules").jsonArray.none {
            it.jsonObject["balancerTag"]?.jsonPrimitive?.content?.startsWith("flow-geoip-") == true
        })
        assertTrue(routing.getValue("balancers").jsonArray.none {
            it.jsonObject["tag"]?.jsonPrimitive?.content?.startsWith("flow-geoip-") == true
        })
        assertEquals("/data/geodata", config.getValue("env").jsonObject.getValue("xray.location.asset").jsonPrimitive.content)
    }

    @Test
    fun `chain sends every entry through fixed exit and disables sticky`() {
        val state = testState(
            servers = listOf(server("entry-a"), server("entry-b"), server("exit").copy(available = false)),
            settings = AppSettings(
                strategy = BalanceStrategy.CHAIN,
                chainExitId = "exit",
                chainEntryIds = listOf("entry-a", "entry-b"),
            ),
        )
        val config = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        listOf("entry-a", "entry-b").forEach { entry ->
            val chained = outbounds.single { it["tag"]?.jsonPrimitive?.content == "proxy-chain-$entry" }
            val socketOptions = chained.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
            assertEquals("proxy-$entry", socketOptions.getValue("dialerProxy").jsonPrimitive.content)
            assertEquals("exit.example.com", chained.getValue("settings").jsonObject.getValue("vnext").jsonArray.single()
                .jsonObject.getValue("address").jsonPrimitive.content)
        }
        val balancer = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "flow-balance" }
        assertEquals(listOf("proxy-chain-entry-a", "proxy-chain-entry-b"),
            balancer.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(config.getValue("routing").jsonObject.getValue("rules").jsonArray.none { it.jsonObject["process"] != null })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `chain rejects a single server`() {
        ConfigBuilder.build(testState(
            servers = listOf(server("only")),
            settings = AppSettings(strategy = BalanceStrategy.CHAIN, chainExitId = "only"),
        ), 1)
    }

    @Test
    fun `selected public dns goes directly before dns interceptor`() {
        val state = testState(
            servers = listOf(server("a")),
            settings = AppSettings(dnsProvider = DnsProvider.YANDEX),
        )
        val rules = ConfigBuilder.build(state, 1)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val directDns = rules.indexOfFirst {
            it["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                it["ip"]?.jsonArray?.contains(JsonPrimitive("77.88.8.8")) == true
        }
        val dnsInterceptor = rules.indexOfFirst { it["outboundTag"]?.jsonPrimitive?.content == "dns-out" }
        assertTrue(directDns in 0 until dnsInterceptor)
        assertEquals("53", rules[directDns].getValue("port").jsonPrimitive.content)
    }

    @Test
    fun `fixed server route uses selected active outbound`() {
        val route = RouteRule("r", "Work", listOf("domain:work.example"), action = RouteAction.SERVER, serverId = "b")
        val config = ConfigBuilder.build(testState(servers = listOf(server("a"), server("b")), routes = listOf(route)), 1)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray
        val custom = rules.single { it.jsonObject["domain"] != null }.jsonObject
        assertEquals("proxy-b", custom.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `failed nodes are excluded and sticky app has stable route`() {
        val state = testState(servers = listOf(server("a").copy(available = false), server("b")))
        val config = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
        val balancer = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }.single { it["tag"]?.jsonPrimitive?.content == "flow-balance" }
        assertEquals(listOf("proxy-b"), balancer.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
        val sticky = config.getValue("routing").jsonObject.getValue("rules").jsonArray.single {
            it.jsonObject["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true
        }.jsonObject
        assertEquals("proxy-b", sticky.getValue("outboundTag").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.any { it["inboundTag"]?.jsonArray?.contains(JsonPrimitive("probe-a")) == true && it["outboundTag"]?.jsonPrimitive?.content == "proxy-a" })
        assertEquals(2, config.getValue("inbounds").jsonArray.count { it.jsonObject["tag"]?.jsonPrimitive?.content?.startsWith("probe-") == true })
    }

    @Test
    fun `sticky avoids server whose latest check failed before confirmed exclusion`() {
        val state = testState(servers = listOf(
            server("a").copy(available = true, latencyMs = -1, failedChecks = 1),
            server("b").copy(available = true, latencyMs = 120),
        ))
        val rules = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val sticky = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("proxy-b", sticky.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `without successful sticky candidates app uses main balancer`() {
        val state = testState(servers = listOf(server("a").copy(available = true, latencyMs = -1, failedChecks = 1)))
        val rules = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.none { it["process"] != null })
        assertEquals("flow-balance", rules.last().getValue("balancerTag").jsonPrimitive.content)
    }

    @Test
    fun `least load writes weights and diagnostic inbounds stay local`() {
        val state = testState(servers = listOf(server("a").copy(weight = 4)), settings = AppSettings(strategy = BalanceStrategy.LEAST_LOAD))
        val config = ConfigBuilder.build(state, 1)
        val strategy = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }.single { it["tag"]?.jsonPrimitive?.content == "flow-balance" }.getValue("strategy").jsonObject
        val cost = strategy.getValue("settings").jsonObject.getValue("costs").jsonArray.single().jsonObject
        assertEquals(4, cost.getValue("value").jsonPrimitive.int)
        val probe = config.getValue("inbounds").jsonArray.last().jsonObject
        assertEquals("127.0.0.1", probe.getValue("listen").jsonPrimitive.content)
        assertEquals(ConfigBuilder.PROBE_PORT_BASE, probe.getValue("port").jsonPrimitive.int)
    }

    @Test
    fun `blocked profile proxies only regional lists and uses direct fallback`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(regionProfile = RegionRouteProfile.BLOCKED_VPN))
        val config = ConfigBuilder.build(state, 1, assetPath = "/data/geodata")
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.any { it["domain"]?.jsonArray?.contains(JsonPrimitive("ext:geosite-ru-only.dat:ru-blocked")) == true })
        assertTrue(rules.any { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:t.me")) == true })
        assertEquals("direct", rules.last().getValue("outboundTag").jsonPrimitive.content)
        assertEquals("/data/geodata", config.getValue("env").jsonObject.getValue("xray.location.asset").jsonPrimitive.content)
    }

    @Test
    fun `russian direct profile precedes sticky and catch all`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(regionProfile = RegionRouteProfile.RU_DIRECT))
        val rules = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123), "/data/geodata")
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val regional = rules.indexOfFirst { it["ip"]?.jsonArray?.contains(JsonPrimitive("ext:geoip-ru-only.dat:ru-whitelist")) == true }
        val sticky = rules.indexOfFirst { it["process"] != null }
        assertTrue(regional in 0 until sticky)
        assertTrue(rules.last().containsKey("balancerTag"))
    }

    @Test
    fun `russian app preset selects only installed known packages`() {
        val selected = RussianApps.installedMatches(listOf("com.vkontakte.android", "org.example", "ru.yandex.taxi"))
        assertEquals(setOf("com.vkontakte.android", "ru.yandex.taxi"), selected)
    }

    @Test
    fun `qwdtt fallback keeps vless probes and routes traffic to socks`() {
        val config = ConfigBuilder.build(testState(servers = listOf(server("a"))), 1, qwdttPort = 49500)
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        val qwdtt = outbounds.single { it["tag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG }
        val socksServer = qwdtt.getValue("settings").jsonObject.getValue("servers").jsonArray.single().jsonObject
        assertEquals(49500, socksServer.getValue("port").jsonPrimitive.int)
        // QWDTT SOCKS5 (форк things-go/go-socks5) тянет UDP ASSOCIATE — включаем для WG-звена.
        assertEquals(true, socksServer.getValue("udp").jsonPrimitive.boolean)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val quic = rules.single { it["port"]?.jsonPrimitive?.content == "443" && it["network"]?.jsonPrimitive?.content == "udp" }
        assertEquals("block", quic.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.indexOf(quic) < rules.lastIndex)
        assertEquals(ConfigBuilder.QWDDT_TAG, rules.last().getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.any { it["outboundTag"]?.jsonPrimitive?.content == "proxy-a" && it["inboundTag"] != null })
    }

    @Test
    fun `qwdtt honors direct custom rules and blocked profile fallback`() {
        val directRule = RouteRule("r", "Direct", listOf("domain:example.com"), action = RouteAction.DIRECT)
        val state = testState(servers = listOf(server("a")), routes = listOf(directRule),
            settings = AppSettings(qwdttRegionProfile = RegionRouteProfile.BLOCKED_VPN))
        val rules = ConfigBuilder.build(state, 1, assetPath = "/data/geodata", qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("direct", rules.single {
            it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:example.com")) == true
        }.getValue("outboundTag").jsonPrimitive.content)
        val blocked = rules.single {
            it["domain"]?.jsonArray?.contains(JsonPrimitive("ext:geosite-ru-only.dat:ru-blocked")) == true &&
                it["outboundTag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG
        }
        assertEquals(ConfigBuilder.QWDDT_TAG, blocked.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(blocked.getValue("domain").jsonArray.contains(JsonPrimitive("domain:googlevideo.com")))
        assertEquals("direct", rules.last().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `whitelist preset contains direct domains and installed apps`() {
        assertTrue(WhitelistPreset.domains.contains("domain:gosuslugi.ru"))
        val apps = listOf("com.vkontakte.android" to "VK", "org.example" to "Other")
        assertEquals(setOf("com.vkontakte.android"), WhitelistPreset.installedMatches(apps))
    }

    @Test
    fun `qwdtt keeps russian whitelist direct`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(qwdttRegionProfile = RegionRouteProfile.RU_DIRECT))
        val rules = ConfigBuilder.build(state, 1, assetPath = "/data/geodata", qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("direct", rules.single {
            it["ip"]?.jsonArray?.contains(JsonPrimitive("ext:geoip-ru-only.dat:ru-whitelist")) == true
        }.getValue("outboundTag").jsonPrimitive.content)
        assertEquals(ConfigBuilder.QWDDT_TAG, rules.last().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `vless and qwdtt use independent regional profiles`() {
        val settings = AppSettings(regionProfile = RegionRouteProfile.RU_DIRECT, qwdttRegionProfile = RegionRouteProfile.ALL_VPN)
        val state = testState(servers = listOf(server("a")), settings = settings)
        val vlessRules = ConfigBuilder.build(state, 1, assetPath = "/data/geodata")
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(vlessRules.any { it["ip"]?.jsonArray?.contains(JsonPrimitive("ext:geoip-ru-only.dat:ru-whitelist")) == true })
        val qwdttConfig = ConfigBuilder.build(state, 1, assetPath = "/data/geodata", qwdttPort = 49500)
        val qwdttRules = qwdttConfig.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(qwdttRules.none { it["ip"]?.jsonArray?.contains(JsonPrimitive("ext:geoip-ru-only.dat:ru-whitelist")) == true })
        assertTrue(qwdttConfig.getValue("env").jsonObject["xray.location.asset"] == null)
    }

    @Test
    fun `qwdtt only works without vless and sends catch all to vk`() {
        val state = testState().copy(groups = listOf(ServerGroup("g", "Test", qwdttOnly = true, useQwdttFallback = true)))
        val config = ConfigBuilder.build(state, 1, qwdttPort = 49500)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals(ConfigBuilder.QWDDT_TAG, rules.last().getValue("outboundTag").jsonPrimitive.content)
        assertTrue(config.getValue("routing").jsonObject.getValue("balancers").jsonArray.isEmpty())
        assertTrue(config.getValue("outbounds").jsonArray.any {
            it.jsonObject["tag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG
        })
    }

    @Test
    fun `all direct cannot be overridden by sticky sessions`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(regionProfile = RegionRouteProfile.ALL_DIRECT))
        val rules = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.none { it["process"] != null })
        assertEquals("direct", rules.last().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `only whitelist uses vpn and everything else is direct`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(regionProfile = RegionRouteProfile.WHITELIST_VPN))
        val rules = ConfigBuilder.build(state, 1, mapOf("example.app" to 10123))
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val whitelist = rules.single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:gosuslugi.ru")) == true }
        assertEquals("flow-balance", whitelist.getValue("balancerTag").jsonPrimitive.content)
        assertTrue(rules.none { it["process"] != null })
        assertEquals("direct", rules.last().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `all direct works without proxy servers`() {
        val state = testState(settings = AppSettings(regionProfile = RegionRouteProfile.ALL_DIRECT))
        val config = ConfigBuilder.build(state, 1)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("direct", rules.last().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `qwdtt handles fixed server rule when selected vless is unavailable`() {
        val fixed = RouteRule("r", "Fixed", listOf("domain:example.com"), action = RouteAction.SERVER, serverId = "missing")
        val state = testState(servers = listOf(server("a")), routes = listOf(fixed),
            settings = AppSettings(qwdttRegionProfile = RegionRouteProfile.ALL_DIRECT))
        val rules = ConfigBuilder.build(state, 1, qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals(ConfigBuilder.QWDDT_TAG, rules.single {
            it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:example.com")) == true &&
                it["outboundTag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG
        }.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `dns hijack precedes custom and sticky routes`() {
        val route = RouteRule("r", "Custom", listOf("domain:example.com"), action = RouteAction.DIRECT)
        val rules = ConfigBuilder.build(testState(servers = listOf(server("a")), routes = listOf(route)), 1,
            mapOf("example.app" to 10123)).getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val dns = rules.indexOfFirst { it["port"]?.jsonPrimitive?.content == "53" }
        assertTrue(dns >= 0)
        assertTrue(dns < rules.indexOfFirst { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:example.com")) == true })
        assertTrue(dns < rules.indexOfFirst { it["process"] != null })
    }

    @Test
    fun `fixed server route does not silently move to another server`() {
        val fixed = RouteRule("r", "Fixed", listOf("domain:example.com"), action = RouteAction.SERVER, serverId = "a")
        val state = testState(servers = listOf(server("a").copy(available = false), server("b")), routes = listOf(fixed))
        val rules = ConfigBuilder.build(state, 1).getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("proxy-a", rules.single {
            it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:example.com")) == true
        }.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `qwdtt blocked profile rejects YouTube QUIC before proxying TCP`() {
        val state = testState(servers = listOf(server("a")), settings = AppSettings(qwdttRegionProfile = RegionRouteProfile.BLOCKED_VPN))
        val rules = ConfigBuilder.build(state, 1, assetPath = "/data/geodata", qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val quic = rules.single {
            it["port"]?.jsonPrimitive?.content == "443" && it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:googlevideo.com")) == true
        }
        val proxy = rules.single {
            it["outboundTag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG && it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:googlevideo.com")) == true
        }
        assertEquals("block", quic.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.indexOf(quic) < rules.indexOf(proxy))
    }

    @Test
    fun `qwdtt direct custom route keeps QUIC direct`() {
        val direct = RouteRule("r", "Direct", listOf("domain:youtube.com"), action = RouteAction.DIRECT)
        val state = testState(servers = listOf(server("a")), routes = listOf(direct))
        val rules = ConfigBuilder.build(state, 1, qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val youtube = rules.single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:youtube.com")) == true }
        assertEquals("direct", youtube.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.none { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:youtube.com")) == true && it["outboundTag"]?.jsonPrimitive?.content == "block" })
    }

    @Test
    fun `probe ports follow stable server id order`() {
        val config = ConfigBuilder.build(testState(servers = listOf(server("b"), server("a"))), 1)
        val probes = config.getValue("inbounds").jsonArray.map { it.jsonObject }
            .filter { it["tag"]?.jsonPrimitive?.content?.startsWith("probe-") == true }
            .associate { it.getValue("tag").jsonPrimitive.content to it.getValue("port").jsonPrimitive.int }
        assertEquals(ConfigBuilder.PROBE_PORT_BASE, probes.getValue("probe-a"))
        assertEquals(ConfigBuilder.PROBE_PORT_BASE + 1, probes.getValue("probe-b"))
    }

    @Test
    fun `balance rule can use another group with matching probes`() {
        val other = server("z").copy(groupId = "other")
        val route = RouteRule("r", "Other", listOf("domain:other.example"), action = RouteAction.BALANCE, groupId = "other")
        val state = testState(servers = listOf(server("a"), other), routes = listOf(route)).copy(
            groups = listOf(ServerGroup("g", "Test"), ServerGroup("other", "Other")),
        )
        val config = ConfigBuilder.build(state, 1)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val custom = rules.single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:other.example")) == true }
        assertEquals("flow-group-other", custom.getValue("balancerTag").jsonPrimitive.content)
        val balancer = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "flow-group-other" }
        assertEquals(listOf("proxy-z"), balancer.getValue("selector").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(config.getValue("outbounds").jsonArray.any { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy-z" })
        assertTrue(config.getValue("inbounds").jsonArray.any { it.jsonObject["tag"]?.jsonPrimitive?.content == "probe-z" })
    }

    @Test
    fun `removed balance group falls back to main balancer`() {
        val route = RouteRule("r", "Missing", listOf("domain:missing.example"), action = RouteAction.BALANCE, groupId = "missing")
        val config = ConfigBuilder.build(testState(servers = listOf(server("a")), routes = listOf(route)), 1)
        val custom = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
            .single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:missing.example")) == true }
        assertEquals("flow-balance", custom.getValue("balancerTag").jsonPrimitive.content)
        assertTrue(config.getValue("routing").jsonObject.getValue("balancers").jsonArray.none {
            it.jsonObject["tag"]?.jsonPrimitive?.content == "flow-group-missing"
        })
    }

    @Test
    fun `empty balance group falls back to main balancer`() {
        val route = RouteRule("r", "Empty", listOf("domain:empty.example"), action = RouteAction.BALANCE, groupId = "empty")
        val state = testState(servers = listOf(server("a")), routes = listOf(route)).copy(
            groups = listOf(ServerGroup("g", "Test"), ServerGroup("empty", "Empty")),
        )
        val custom = ConfigBuilder.build(state, 1).getValue("routing").jsonObject.getValue("rules").jsonArray
            .map { it.jsonObject }.single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:empty.example")) == true }
        assertEquals("flow-balance", custom.getValue("balancerTag").jsonPrimitive.content)
    }

    @Test
    fun `all direct without servers never emits dangling balancer`() {
        val route = RouteRule("r", "Balance", listOf("domain:balance.example"), action = RouteAction.BALANCE, groupId = "other")
        val state = testState(routes = listOf(route), settings = AppSettings(regionProfile = RegionRouteProfile.ALL_DIRECT)).copy(
            groups = listOf(ServerGroup("g", "Test"), ServerGroup("other", "Other")),
        )
        val config = ConfigBuilder.build(state, 1)
        val custom = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
            .single { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:balance.example")) == true }
        assertEquals("direct", custom.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(!custom.containsKey("balancerTag"))
        assertTrue(config.getValue("routing").jsonObject.getValue("balancers").jsonArray.isEmpty())
    }

    @Test
    fun `blocking config routes all VPN traffic to blackhole`() {
        val config = ConfigBuilder.buildBlocking(23)
        assertEquals("23", config.getValue("env").jsonObject.getValue("xray.tun.fd").jsonPrimitive.content)
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        assertEquals(listOf("block"), outbounds.map { it.getValue("tag").jsonPrimitive.content })
        assertEquals("blackhole", outbounds.single().getValue("protocol").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray
        assertEquals(1, rules.size)
        assertEquals("block", rules.single().jsonObject.getValue("outboundTag").jsonPrimitive.content)
        assertEquals("tcp,udp", rules.single().jsonObject.getValue("network").jsonPrimitive.content)
        assertTrue(!config.containsKey("metrics"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `empty pool is rejected`() {
        ConfigBuilder.build(testState(), 1)
    }

    private fun profileState(
        parts: List<ProfilePart>,
        servers: List<ServerNode> = listOf(server("a"), server("b")),
        profileId: String = "p1",
        tunnelPrivateNetworks: Boolean = false,
    ) = testState(
        servers = servers,
        settings = AppSettings(
            profilesEnabled = true,
            profiles = listOf(RoutingProfile(profileId, "Test profile", parts, tunnelPrivateNetworks)),
            appProfiles = mapOf("com.example.app" to profileId),
        ),
    )

    @Test
    fun `profile with single qwdtt part routes app to qwdtt socks`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.QWDTT))), 1,
            mapOf("com.example.app" to 10123), qwdttPort = 49500,
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.last { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals(ConfigBuilder.QWDDT_TAG, profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile qwdtt rejects QUIC before app catch all`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.QWDTT))), 1,
            mapOf("com.example.app" to 10123), qwdttPort = 49500,
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val appRules = rules.filter { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        val quic = appRules.single {
            it["port"]?.jsonPrimitive?.content == "443" && it["network"]?.jsonPrimitive?.content == "udp"
        }
        val proxy = appRules.single { it["port"] == null }
        assertEquals("block", quic.getValue("outboundTag").jsonPrimitive.content)
        assertEquals(ConfigBuilder.QWDDT_TAG, proxy.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.indexOf(quic) < rules.indexOf(proxy))
    }

    @Test
    fun `profile with single server part routes app to that server`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "b"))), 1,
            mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("proxy-b", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile with group part routes app to group balancer`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.GROUP, "g"))), 1,
            mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("flow-group-g", profileRule.getValue("balancerTag").jsonPrimitive.content)
        val balancers = config.getValue("routing").jsonObject.getValue("balancers").jsonArray.map { it.jsonObject }
        assertTrue(balancers.any { it["tag"]?.jsonPrimitive?.content == "flow-group-g" })
    }

    @Test
    fun `profile chain qwdtt then servers builds dialerProxy chain`() {
        val config = ConfigBuilder.build(
            profileState(listOf(
                ProfilePart(ProfilePartType.QWDTT),
                ProfilePart(ProfilePartType.SERVER, "a"),
                ProfilePart(ProfilePartType.SERVER, "b"),
            )), 1, mapOf("com.example.app" to 10123), qwdttPort = 49500,
        )
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        val w2 = outbounds.single { it["tag"]?.jsonPrimitive?.content == "prof-p1-2" }
        val w3 = outbounds.single { it["tag"]?.jsonPrimitive?.content == "prof-p1-3" }
        assertEquals(ConfigBuilder.QWDDT_TAG,
            w2.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content)
        assertEquals("prof-p1-2",
            w3.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content)
        assertEquals("b.example.com",
            w3.getValue("settings").jsonObject.getValue("vnext").jsonArray.single().jsonObject.getValue("address").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.last { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("prof-p1-3", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile chain of two servers links them and routes app to exit`() {
        val config = ConfigBuilder.build(
            profileState(listOf(
                ProfilePart(ProfilePartType.SERVER, "a"),
                ProfilePart(ProfilePartType.SERVER, "b"),
            )), 1, mapOf("com.example.app" to 10123),
        )
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        val w2 = outbounds.single { it["tag"]?.jsonPrimitive?.content == "prof-p1-2" }
        assertEquals("proxy-a",
            w2.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("prof-p1-2", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile chain containing group is blocked`() {
        val config = ConfigBuilder.build(
            profileState(listOf(
                ProfilePart(ProfilePartType.SERVER, "a"),
                ProfilePart(ProfilePartType.GROUP, "g"),
            )), 1, mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile chain with qwdtt not first is blocked`() {
        val config = ConfigBuilder.build(
            profileState(listOf(
                ProfilePart(ProfilePartType.SERVER, "a"),
                ProfilePart(ProfilePartType.QWDTT),
                ProfilePart(ProfilePartType.SERVER, "b"),
            )), 1, mapOf("com.example.app" to 10123), qwdttPort = 49500,
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun profileBackupOnlyRedirectsConsentingProfilesInAutoMode() {
        val state = profileState(listOf(ProfilePart(ProfilePartType.SERVER, "a")),
            servers = listOf(server("a").copy(available = false), server("b")))
        fun target(mode: ConnectionMode, allow: Boolean, port: Int?): String {
            val snapshot = state.copy(groups = state.groups.map { it.withMode(mode) },
                settings = state.settings.copy(profiles = state.settings.profiles.map { it.copy(allowQwdttBackup = allow) }))
            val config = ConfigBuilder.build(snapshot, 1, mapOf("com.example.app" to 10123), qwdttPort = port)
            return config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
                .last { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
                .getValue("outboundTag").jsonPrimitive.content
        }
        assertEquals(ConfigBuilder.QWDDT_TAG, target(ConnectionMode.AUTO, true, 49500))
        assertEquals("block", target(ConnectionMode.AUTO, true, null))
        assertEquals("block", target(ConnectionMode.AUTO, false, 49500))
        assertEquals("block", target(ConnectionMode.VLESS, true, 49500))
    }

    @Test
    fun `profile with unavailable server part is blocked`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "a")),
                servers = listOf(server("a").copy(available = false), server("b"))),
            1, mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile qwdtt part blocked when qwdtt not running`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.QWDTT))), 1,
            mapOf("com.example.app" to 10123), qwdttPort = null,
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profiles mode disables sticky per-app hashing`() {
        val state = testState(
            servers = listOf(server("a"), server("b")),
            settings = AppSettings(profilesEnabled = true, profiles = emptyList(), appProfiles = emptyMap()),
        )
        val config = ConfigBuilder.build(state, 1, mapOf("com.example.app" to 10123, "other.app" to 20123))
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.none { it["process"] != null })
    }

    @Test
    fun `assigned app without uid gets no rule`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "a"))), 1, emptyMap(),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(rules.none { it["process"] != null })
    }

    @Test
    fun `profiles ignored when disabled`() {
        val state = testState(
            servers = listOf(server("a")),
            settings = AppSettings(
                profilesEnabled = false,
                profiles = listOf(RoutingProfile("p1", "S", listOf(ProfilePart(ProfilePartType.SERVER, "a")))),
                appProfiles = mapOf("com.example.app" to "p1"),
            ),
        )
        val config = ConfigBuilder.build(state, 1, mapOf("com.example.app" to 10123))
        assertTrue(config.getValue("outbounds").jsonArray.none {
            it.jsonObject["tag"]?.jsonPrimitive?.content?.startsWith("prof-") == true
        })
    }

    @Test
    fun `profile with private networks option routes local addresses through profile`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "b")), tunnelPrivateNetworks = true), 1,
            mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val privateProfileIndex = rules.indexOfFirst { rule ->
            rule["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true &&
                rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "192.168.0.0/16" } == true
        }
        assertTrue(privateProfileIndex >= 0)
        val privateProfileRule = rules[privateProfileIndex]
        assertEquals("proxy-b", privateProfileRule.getValue("outboundTag").jsonPrimitive.content)
        val privateIps = privateProfileRule.getValue("ip").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(privateIps.containsAll(listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "::1/128", "fc00::/7")))
        val directPrivateIndex = rules.indexOfFirst { rule ->
            rule["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "192.168.0.0/16" } == true
        }
        assertTrue(directPrivateIndex > privateProfileIndex)
        val appRule = rules.single { rule ->
            rule["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true && rule["ip"] == null
        }
        assertEquals("proxy-b", appRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile without private networks option leaves local addresses direct`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "b"))), 1,
            mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val appRules = rules.filter { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals(1, appRules.size)
        assertEquals("proxy-b", appRules.single().getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.none { it["process"] != null && it["ip"] != null })
        assertTrue(rules.any { it["outboundTag"]?.jsonPrimitive?.content == "direct" && it["ip"] != null })
    }

    private fun wgConfig(id: String = "wg1") = WireGuardConfig(
        id = id,
        name = "WG $id",
        secretKey = "yK1U2tX9Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5=",
        address = "10.6.0.2/32",
        peers = listOf(WireGuardPeer(publicKey = "peerPublicKey==", endpoint = "wg.example.com:51820")),
    )

    private fun wgState(
        parts: List<ProfilePart>,
        wireguardConfigs: List<WireGuardConfig> = listOf(wgConfig()),
    ) = testState(
        servers = listOf(server("a"), server("b")),
        settings = AppSettings(
            profilesEnabled = true,
            profiles = listOf(RoutingProfile("p1", "Test profile", parts)),
            appProfiles = mapOf("com.example.app" to "p1"),
            wireguardConfigs = wireguardConfigs,
        ),
    )

    @Test
    fun `wireguard part routes app to wireguard outbound`() {
        val config = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1"))), 1,
            mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("wg-wg1", profileRule.getValue("outboundTag").jsonPrimitive.content)
        val wg = config.getValue("outbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "wg-wg1" }
        assertEquals("wireguard", wg.getValue("protocol").jsonPrimitive.content)
        val settings = wg.getValue("settings").jsonObject
        assertEquals("10.6.0.2/32", settings.getValue("address").jsonArray.single().jsonPrimitive.content)
        assertEquals("yK1U2tX9Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5Z5=",
            settings.getValue("secretKey").jsonPrimitive.content)
        assertEquals("wg.example.com:51820",
            settings.getValue("peers").jsonArray.single().jsonObject.getValue("endpoint").jsonPrimitive.content)
    }

    @Test
    fun `wireguard as middle chain hop dials through previous outbound`() {
        val config = ConfigBuilder.build(
            wgState(listOf(
                ProfilePart(ProfilePartType.SERVER, "a"),
                ProfilePart(ProfilePartType.WIREGUARD, "wg1"),
            )), 1, mapOf("com.example.app" to 10123),
        )
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        val hop = outbounds.single { it["tag"]?.jsonPrimitive?.content == "prof-p1-2" }
        assertEquals("wireguard", hop.getValue("protocol").jsonPrimitive.content)
        assertEquals("proxy-a",
            hop.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("prof-p1-2", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `wireguard as first chain hop is used as dialer by next outbound`() {
        val config = ConfigBuilder.build(
            wgState(listOf(
                ProfilePart(ProfilePartType.WIREGUARD, "wg1"),
                ProfilePart(ProfilePartType.SERVER, "b"),
            )), 1, mapOf("com.example.app" to 10123),
        )
        val outbounds = config.getValue("outbounds").jsonArray.map { it.jsonObject }
        assertTrue(outbounds.any { it["tag"]?.jsonPrimitive?.content == "wg-wg1" && it["protocol"]?.jsonPrimitive?.content == "wireguard" })
        val hop = outbounds.single { it["tag"]?.jsonPrimitive?.content == "prof-p1-2" }
        assertEquals("wg-wg1",
            hop.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content)
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("prof-p1-2", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `wireguard part without config blocks app`() {
        val config = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "nope")), wireguardConfigs = emptyList()),
            1, mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `incomplete wireguard config blocks app`() {
        val config = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1")),
                wireguardConfigs = listOf(wgConfig().copy(peers = emptyList()))),
            1, mapOf("com.example.app" to 10123),
        )
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profileRule = rules.single { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        assertEquals("block", profileRule.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `shared wireguard config emits single outbound for two profiles`() {
        val state = testState(
            servers = listOf(server("a")),
            settings = AppSettings(
                profilesEnabled = true,
                profiles = listOf(
                    RoutingProfile("p1", "P1", listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1"))),
                    RoutingProfile("p2", "P2", listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1"))),
                ),
                appProfiles = mapOf("app.one" to "p1", "app.two" to "p2"),
                wireguardConfigs = listOf(wgConfig()),
            ),
        )
        val config = ConfigBuilder.build(state, 1, mapOf("app.one" to 10123, "app.two" to 20123))
        val wgCount = config.getValue("outbounds").jsonArray.map { it.jsonObject }
            .count { it["tag"]?.jsonPrimitive?.content == "wg-wg1" }
        assertEquals(1, wgCount)
    }

    @Test
    fun `profiles enabled sets sniffing routeOnly so process rules match`() {
        val config = ConfigBuilder.build(
            profileState(listOf(ProfilePart(ProfilePartType.SERVER, "b"))), 1,
            mapOf("com.example.app" to 10123),
        )
        val tun = config.getValue("inbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "tun-in" }
        assertTrue(tun.getValue("sniffing").jsonObject.getValue("routeOnly").jsonPrimitive.boolean)
    }

    @Test
    fun `profiles disabled leaves sniffing routeOnly unset`() {
        val config = ConfigBuilder.build(testState(servers = listOf(server("a"))), 1)
        val tun = config.getValue("inbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "tun-in" }
        assertTrue(!tun.getValue("sniffing").jsonObject.containsKey("routeOnly"))
    }

    @Test
    fun `wireguard config emits remoteDNS and allowedIPs`() {
        val cfg = wgConfig().copy(
            dns = listOf("1.1.1.1", "2606:4700:4700::1111"),
            peers = listOf(WireGuardPeer(
                publicKey = "peerPublicKey==",
                endpoint = "wg.example.com:51820",
                allowedIPs = listOf("0.0.0.0/0", "10.0.0.0/8"),
            )),
        )
        val config = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1")), wireguardConfigs = listOf(cfg)),
            1, mapOf("com.example.app" to 10123),
        )
        val settings = config.getValue("outbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "wg-wg1" }
            .getValue("settings").jsonObject
        assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"),
            settings.getValue("remoteDNS").jsonArray.map { it.jsonPrimitive.content })
        val peer = settings.getValue("peers").jsonArray.single().jsonObject
        assertEquals(listOf("0.0.0.0/0", "10.0.0.0/8"),
            peer.getValue("allowedIPs").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `wireguard config omits empty fields and drops invalid DNS or allowedIPs`() {
        val empty = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1"))),
            1, mapOf("com.example.app" to 10123),
        )
        val emptySettings = empty.getValue("outbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "wg-wg1" }
            .getValue("settings").jsonObject
        assertTrue(!emptySettings.containsKey("remoteDNS"))
        assertTrue(!emptySettings.getValue("peers").jsonArray.single().jsonObject.containsKey("allowedIPs"))

        val bad = wgConfig().copy(
            dns = listOf("example.com", "1.1.1.1:53", "1.1.1.1"),
            peers = listOf(WireGuardPeer(
                publicKey = "peerPublicKey==",
                endpoint = "wg.example.com:51820",
                allowedIPs = listOf("not-cidr", "10.0.0.0/33", "10.0.0.0/8"),
            )),
        )
        val config = ConfigBuilder.build(
            wgState(listOf(ProfilePart(ProfilePartType.WIREGUARD, "wg1")), wireguardConfigs = listOf(bad)),
            1, mapOf("com.example.app" to 10123),
        )
        val settings = config.getValue("outbounds").jsonArray.map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "wg-wg1" }
            .getValue("settings").jsonObject
        assertEquals(listOf("1.1.1.1"),
            settings.getValue("remoteDNS").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("10.0.0.0/8"),
            settings.getValue("peers").jsonArray.single().jsonObject.getValue("allowedIPs").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `app profile precedes custom direct domain rules`() {
        val direct = RouteRule("direct-youtube", "YouTube direct", listOf("domain:youtube.com"), action = RouteAction.DIRECT)
        val state = profileState(listOf(ProfilePart(ProfilePartType.QWDTT))).copy(routes = listOf(direct))
        val rules = ConfigBuilder.build(state, 1, mapOf("com.example.app" to 10123), qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profile = rules.indexOfLast { it["process"]?.jsonArray?.contains(JsonPrimitive("10123")) == true }
        val global = rules.indexOfFirst { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:youtube.com")) == true }
        assertTrue(profile in 0 until global)
        assertEquals(ConfigBuilder.QWDDT_TAG, rules[profile].getValue("outboundTag").jsonPrimitive.content)
        assertEquals("direct", rules[global].getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `profile qwdtt does not turn vless regional rules into qwdtt fallback`() {
        val base = profileState(listOf(ProfilePart(ProfilePartType.QWDTT)))
        val state = base.copy(settings = base.settings.copy(
            regionProfile = RegionRouteProfile.BLOCKED_VPN,
            qwdttRegionProfile = RegionRouteProfile.ALL_DIRECT,
        ))
        val rules = ConfigBuilder.build(state, 1, mapOf("com.example.app" to 10123), assetPath = "/data/geodata", qwdttPort = 49500)
            .getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val profile = rules.indexOfFirst { it["process"] != null }
        val regional = rules.indexOfFirst { it["domain"]?.jsonArray?.contains(JsonPrimitive("domain:youtube.com")) == true }
        assertTrue(profile in 0 until regional)
        assertEquals("flow-balance", rules[regional].getValue("balancerTag").jsonPrimitive.content)
        assertTrue(rules.none { it["network"]?.jsonPrimitive?.content == "tcp,udp" && it["outboundTag"]?.jsonPrimitive?.content == ConfigBuilder.QWDDT_TAG })
    }

    @Test fun qwdttOnlyIgnoresMissingManualVlessSelection() {
        val state = testState(settings = AppSettings(strategy = BalanceStrategy.MANUAL, manualServerId = "gone"))
            .copy(groups = listOf(ServerGroup("g", "Test", qwdttOnly = true)))
        val config = ConfigBuilder.build(state, 1, qwdttPort = 49500)
        assertEquals(ConfigBuilder.QWDDT_TAG, config.getValue("routing").jsonObject.getValue("rules")
            .jsonArray.last().jsonObject.getValue("outboundTag").jsonPrimitive.content)
    }
}
