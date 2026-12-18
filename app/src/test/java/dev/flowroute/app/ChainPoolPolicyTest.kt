package dev.flowroute.app

import dev.flowroute.app.data.AppSettings
import dev.flowroute.app.data.ChainPoolPolicy
import dev.flowroute.app.data.ServerNode
import kotlin.random.Random
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChainPoolPolicyTest {
    @Test
    fun `rotation preserves exit and replaces roughly one third of entries`() {
        val current = listOf("a", "b", "c", "d", "e", "f")
        val candidates = listOf("a", "b", "c", "d", "e", "f", "g", "h", "exit")
        val next = ChainPoolPolicy.rotate(current, candidates, "exit", Random(42))
        assertEquals(6, next.size)
        assertEquals(4, next.count { it in current })
        assertEquals(2, next.count { it in listOf("g", "h") })
        assertFalse("exit" in next)
    }

    @Test
    fun `unhealthy entry remains usable when it is the only alternative to exit`() {
        val servers = listOf(
            ServerNode("exit", name = "Exit", host = "exit.example", port = 443, outbound = JsonObject(emptyMap())),
            ServerNode("entry", name = "Entry", host = "entry.example", port = 443,
                outbound = JsonObject(emptyMap()), available = false),
        )
        val resolved = ChainPoolPolicy.resolve(AppSettings(chainExitId = "exit"), servers)
        assertEquals("exit", resolved.chainExitId)
        assertEquals(listOf("entry"), resolved.chainEntryIds)
    }

    @Test
    fun `manual pool preserves selected entries without filling or rotation`() {
        val servers = listOf("a", "b", "c", "exit").map { id ->
            ServerNode(id, name = id, host = "$id.example", port = 443, outbound = JsonObject(emptyMap()))
        }
        val resolved = ChainPoolPolicy.resolve(AppSettings(
            chainExitId = "exit",
            chainEntryIds = listOf("b", "a"),
            chainAutoRotate = false,
        ), servers)
        assertEquals(listOf("b", "a"), resolved.chainEntryIds)
        assertEquals("exit", resolved.chainExitId)
    }

    @Test
    fun `manual pool selects one entry when selection is empty`() {
        val servers = listOf("a", "b", "exit").map { id ->
            ServerNode(id, name = id, host = "$id.example", port = 443, outbound = JsonObject(emptyMap()))
        }
        val resolved = ChainPoolPolicy.resolve(AppSettings(
            chainExitId = "exit",
            chainAutoRotate = false,
        ), servers)
        assertEquals(1, resolved.chainEntryIds.size)
        assertTrue(resolved.chainEntryIds.single() in listOf("a", "b"))
    }

    @Test
    fun `rotation never duplicates nodes and tolerates small pools`() {
        val next = ChainPoolPolicy.rotate(listOf("a", "b"), listOf("a", "b", "exit"), "exit", Random(7))
        assertEquals(2, next.size)
        assertEquals(next.size, next.toSet().size)
        assertTrue(next.all { it in listOf("a", "b") })
    }
}
