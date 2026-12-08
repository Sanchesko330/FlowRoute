package dev.flowroute.app

import dev.flowroute.app.core.TunnelDnsPolicy
import dev.flowroute.app.data.DnsProvider
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TunnelDnsPolicyTest {
    @Test
    fun explicitProviderControlsTunnelDnsEvenWithIpv6() {
        DnsProvider.entries.filterNot { it == DnsProvider.SYSTEM }.forEach { provider ->
            assertEquals(
                listOf(provider.server.removeSuffix(":53")),
                TunnelDnsPolicy.servers(provider, ipv6Enabled = true),
            )
        }
    }

    @Test
    fun systemDnsUsesUnderlyingNetworkAddresses() {
        val router = InetAddress.getByName("192.168.1.1")
        val ipv6 = InetAddress.getByName("fd00::1")
        assertEquals(
            listOf(router.hostAddress),
            TunnelDnsPolicy.servers(DnsProvider.SYSTEM, listOf(ipv6, router), ipv6Enabled = false),
        )
        assertEquals(
            listOf(router.hostAddress, ipv6.hostAddress),
            TunnelDnsPolicy.servers(DnsProvider.SYSTEM, listOf(ipv6, router), ipv6Enabled = true),
        )
    }

    @Test
    fun systemDnsRejectsUnusableAndDuplicateAddresses() {
        val router = InetAddress.getByName("192.168.1.1")
        val candidates = listOf(
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("0.0.0.0"),
            InetAddress.getByName("169.254.1.1"),
            router,
            router,
        )
        assertEquals(
            listOf(router.hostAddress),
            TunnelDnsPolicy.servers(DnsProvider.SYSTEM, candidates),
        )
        assertThrows(IllegalStateException::class.java) {
            TunnelDnsPolicy.servers(DnsProvider.SYSTEM, listOf(InetAddress.getByName("::1")))
        }
    }
}
