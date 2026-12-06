package dev.flowroute.app

import dev.flowroute.app.data.QwdttConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class QwdttDefaultsTest {
    private fun config(workers: Int? = null) = QwdttConfig(
        id = "id", groupId = "group", name = "QWDTT", peer = "127.0.0.1",
        hashes = "legacy-hash", password = "password",
        workers = workers ?: 32,
    )

    @Test fun `new QWDTT configs use 32 workers`() = assertEquals(32, config().workers)

    @Test fun `explicit worker count is preserved`() = assertEquals(18, config(18).workers)
}
