package dev.flowroute.app.core

import dev.flowroute.app.data.DnsProvider
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

object TunnelDnsPolicy {
    fun servers(
        provider: DnsProvider,
        systemServers: List<InetAddress> = emptyList(),
        ipv6Enabled: Boolean = false,
    ): List<String> {
        if (provider != DnsProvider.SYSTEM) return listOf(provider.server.removeSuffix(":53"))
        val selected = systemServers.asSequence()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }
            .filter { ipv6Enabled || it is Inet4Address }
            .sortedBy { it is Inet6Address }
            .map { checkNotNull(it.hostAddress).substringBefore('%') }
            .distinct()
            .toList()
        check(selected.isNotEmpty()) { "Не удалось определить DNS текущей сети" }
        return selected
    }
}
