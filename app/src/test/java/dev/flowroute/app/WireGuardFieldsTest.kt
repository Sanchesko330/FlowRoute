package dev.flowroute.app

import dev.flowroute.app.data.isWireGuardCidr
import dev.flowroute.app.data.isWireGuardIpLiteral
import dev.flowroute.app.data.parseWireGuardList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardFieldsTest {
    @Test
    fun `parseWireGuardList splits commas spaces and newlines`() {
        assertEquals(
            listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"),
            parseWireGuardList(" 1.1.1.1, 1.0.0.1\n2606:4700:4700::1111 ,"),
        )
        assertEquals(emptyList<String>(), parseWireGuardList("  , \n"))
    }

    @Test
    fun `accepts valid ip literals`() {
        listOf("1.1.1.1", "0.0.0.0", "255.255.255.255", "::1", "::", "2606:4700:4700::1111", "fe80::1", "::ffff:192.0.2.1")
            .forEach { assertTrue(it, isWireGuardIpLiteral(it)) }
    }

    @Test
    fun `rejects invalid dns values`() {
        listOf("example.com", "1.1.1.1:53", "1.1.1", "256.1.1.1", "010.1.1.1", "1.1.1.1/32", "1:::2", "gggg::1")
            .forEach { assertFalse(it, isWireGuardIpLiteral(it)) }
    }

    @Test
    fun `accepts valid allowed ip cidrs`() {
        listOf("0.0.0.0/0", "10.0.0.0/8", "10.0.0.5/32", "::/0", "fd00::/8", "::1/128")
            .forEach { assertTrue(it, isWireGuardCidr(it)) }
    }

    @Test
    fun `rejects invalid allowed ip cidrs`() {
        listOf("10.0.0.0", "not-cidr", "10.0.0.0/33", "::/129", "10.0.0.0/", "/24", "10.0.0.0/08", "10.0.0.0/8/8")
            .forEach { assertFalse(it, isWireGuardCidr(it)) }
    }
}
