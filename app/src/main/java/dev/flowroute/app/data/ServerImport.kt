package dev.flowroute.app.data

import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

fun JsonObject.endpointHost(): String? {
    val settings = this["settings"]?.jsonObject ?: return null
    val flat = settings["address"]?.jsonPrimitive?.content
    if (!flat.isNullOrBlank()) return flat
    return settings["vnext"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("address")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
}

fun JsonObject.endpointPort(): Int? {
    val settings = this["settings"]?.jsonObject ?: return null
    settings["port"]?.jsonPrimitive?.content?.toIntOrNull()?.let { return it }
    return settings["vnext"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("port")?.jsonPrimitive?.content?.toIntOrNull()
}

fun JsonObject.endpointUserId(): String {
    val settings = this["settings"]?.jsonObject ?: return ""
    settings["id"]?.jsonPrimitive?.content?.let { return it }
    return settings["vnext"]?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("users")?.jsonArray?.firstOrNull()?.jsonObject
        ?.get("id")?.jsonPrimitive?.content.orEmpty()
}

val ServerNode.connectionKey: String
    get() = listOf(outbound.endpointHost() ?: host, (outbound.endpointPort() ?: port).toString(), outbound.endpointUserId()).joinToString("|")

fun serverNodesFromOutbounds(
    outbounds: List<JsonObject>,
    subscriptionId: String,
    groupId: String,
    subscriptionName: String,
): List<ServerNode> = outbounds.mapIndexed { index, outbound ->
    val host = outbound.endpointHost() ?: "VLESS"
    val port = outbound.endpointPort() ?: 0
    val name = outbound["tag"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "${subscriptionName} · ${index + 1}"
    ServerNode(
        id = UUID.nameUUIDFromBytes("$subscriptionId:$host:$port:${outbound.endpointUserId()}:$index".toByteArray()).toString(),
        subscriptionId = subscriptionId,
        groupId = groupId,
        name = name,
        host = host,
        port = port,
        outbound = outbound,
        exitCountry = GeoIpRouting.countryFromName(name),
    )
}

// A subscription can expose several transports with the same host, port and user.
private fun ServerNode.importKey() = Triple(groupId.ifBlank { subscriptionId }, connectionKey, outbound - "tag")

fun mergeServerNodes(existing: List<ServerNode>, incoming: List<ServerNode>): List<ServerNode> {
    val seen = existing.mapTo(mutableSetOf()) { it.importKey() }
    return existing + incoming.filter { seen.add(it.importKey()) }
}

fun AppState.refreshServers(updated: Subscription, incoming: List<ServerNode>): AppState {
    val subscription = subscriptions.firstOrNull { it.id == updated.id } ?: return this
    val (old, others) = servers.partition { it.subscriptionId == subscription.id }
    val remaining = old.groupBy { it.connectionKey }.mapValues { it.value.toMutableList() }
    val fresh = incoming.distinctBy { it.importKey() }
    // Reserve exact matches before matching changed transport settings by endpoint.
    val matches = fresh.associateWith { node ->
        val candidates = remaining[node.connectionKey] ?: return@associateWith null
        candidates.firstOrNull { it.importKey() == node.importKey() }?.also { candidates.remove(it) }
    }
    val reservedIds = servers.mapTo(mutableSetOf()) { it.id }
    val replacements = fresh.map { node ->
        val previous = matches[node] ?: remaining[node.connectionKey]?.removeFirstOrNull()
        if (previous == null) {
            // A new transport at an old index can inherit an ID already reserved for another transport.
            if (reservedIds.add(node.id)) node else node.copy(id = UUID.randomUUID().toString())
        } else previous.copy(
            name = node.name, host = node.host, port = node.port, outbound = node.outbound,
            exitCountry = previous.exitCountry.ifBlank { node.exitCountry },
        )
    }
    val merged = mergeServerNodes(others, replacements)
    val removed = old.map { it.id }.toSet() - merged.map { it.id }.toSet()
    return copy(
        subscriptions = subscriptions.map {
            if (it.id == updated.id) it.copy(updatedAt = updated.updatedAt, lastError = "") else it
        },
        servers = merged,
        healthSamples = healthSamples.filterNot { it.serverId in removed },
    )
}
