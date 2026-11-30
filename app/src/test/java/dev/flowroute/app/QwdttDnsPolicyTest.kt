package dev.flowroute.app

import dev.flowroute.app.core.QwdttDnsPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class QwdttDnsPolicyTest {
    @Test
    fun passesOnlyRespondingServersToNativeClient() {
        assertEquals("custom:77.88.8.8", QwdttDnsPolicy.argument(listOf("77.88.8.8")))
        assertEquals("custom:77.88.8.8,1.1.1.1", QwdttDnsPolicy.argument(listOf("77.88.8.8", "1.1.1.1", "77.88.8.8")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyDnsPool() {
        QwdttDnsPolicy.argument(emptyList())
    }
}
