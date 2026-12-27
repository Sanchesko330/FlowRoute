package dev.flowroute.app

import dev.flowroute.app.data.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ServerImportTest {
    private fun flat(id: String, host: String = "example.com", port: Int = 443) = buildJsonObject {
        put("protocol", "vless")
        put("settings", buildJsonObject {
            put("address", host); put("port", port); put("id", id); put("encryption", "none")
        })
    }

    private fun nested(id: String) = buildJsonObject {
        put("protocol", "vless")
        put("settings", buildJsonObject {
            put("vnext", buildJsonArray { add(buildJsonObject {
                put("address", "nested.example"); put("port", 8443)
                put("users", buildJsonArray { add(buildJsonObject { put("id", id) }) })
            }) })
        })
    }

    @Test
    fun `flat and nested Xray formats expose real endpoints`() {
        assertEquals("example.com", flat("a").endpointHost())
        assertEquals(443, flat("a").endpointPort())
        assertEquals("nested.example", nested("a").endpointHost())
        assertEquals(8443, nested("a").endpointPort())
    }

    @Test
    fun `different users on same endpoint are not duplicates`() {
        val nodes = serverNodesFromOutbounds(listOf(flat("user-a"), flat("user-b")), "sub", "group", "Test")
        val merged = mergeServerNodes(emptyList(), nodes)
        assertEquals(2, merged.size)
        assertNotEquals(merged[0].connectionKey, merged[1].connectionKey)
    }

    @Test
    fun `reimport preserves user state by full connection identity`() {
        val original = serverNodesFromOutbounds(listOf(flat("user-a")), "sub", "group", "Test").single()
            .copy(enabled = false, weight = 7)
        val imported = serverNodesFromOutbounds(listOf(flat("user-a")), "new-sub", "group", "Test").single()
        val merged = mergeServerNodes(listOf(original), listOf(imported)).single()
        assertEquals(original.id, merged.id)
        assertEquals(false, merged.enabled)
        assertEquals(7, merged.weight)
    }

    @Test fun sameServerCanBeAddedToDifferentGroupsOnce() {
        val a = serverNodesFromOutbounds(listOf(flat("user")), "sub1", "one", "Test")
        val b = serverNodesFromOutbounds(listOf(flat("user")), "sub2", "two", "Test")
        assertEquals(a + b, mergeServerNodes(a, b + b))
    }

    @Test fun refreshPreservesUserChoicesAcrossReorderingAndRemovesMissingServers() {
        val subscription = Subscription("sub", "Test", groupId = "group", autoRefresh = false, lastError = "offline")
        fun nodes(vararg ids: String) = serverNodesFromOutbounds(ids.map { flat(it) }, "sub", "group", "Test")
        val old = nodes("a", "b", "c")
        val custom = old.first().copy(enabled = false, weight = 7, exitCountry = "FR", latencyMs = 65)
        val state = AppState(subscriptions = listOf(subscription), servers = listOf(custom) + old.drop(1))
        val fresh = nodes("b", "a")
        val refreshed = state.refreshServers(subscription.copy(autoRefresh = true, updatedAt = 123), fresh)
        assertEquals(subscription.copy(updatedAt = 123, lastError = ""), refreshed.subscriptions.single())
        assertEquals(listOf(old[1].id, custom.id), refreshed.servers.map { it.id })
        assertEquals(custom.copy(name = fresh[1].name), refreshed.servers.last())
        assertEquals(AppState(), AppState().refreshServers(subscription, fresh))
    }

    @Test fun refreshKeepsDistinctTransportSettingsAndUpdatesOutbounds() {
        val sub = Subscription("sub", "Test", groupId = "group")
        fun node(network: String) = JsonObject(flat("user") + ("streamSettings" to buildJsonObject { put("network", network) }))
        fun nodes(vararg networks: String) = serverNodesFromOutbounds(networks.map(::node), "sub", "group", "Test")
        val old = nodes("tcp", "ws")
        val state = AppState(subscriptions = listOf(sub), servers = old)
        val refreshed = state.refreshServers(sub, nodes("grpc", "tcp"))
        assertEquals(listOf(old.last().id, old.first().id), refreshed.servers.map { it.id })
        assertEquals(node("grpc"), refreshed.servers.first().outbound)
    }

    @Test fun insertingTransportBeforeExistingEndpointDoesNotReuseItsId() {
        val sub = Subscription("sub", "Test", groupId = "group")
        val tcp = flat("user")
        val ws = JsonObject(tcp + ("streamSettings" to buildJsonObject { put("network", "ws") }))
        fun nodes(vararg configs: JsonObject) = serverNodesFromOutbounds(configs.toList(), "sub", "group", "Test")
        val old = nodes(tcp)
        val state = AppState(subscriptions = listOf(sub), servers = old)
        val refreshed = state.refreshServers(sub, nodes(ws, tcp))
        assertEquals(old.single().id, refreshed.servers.last().id)
        assertNotEquals(old.single().id, refreshed.servers.first().id)
    }
}
