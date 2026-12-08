package dev.flowroute.app

import dev.flowroute.app.data.SubscriptionImporter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionImporterTest {
    @Test
    fun relativeSubscriptionAddressHasRussianValidationError() = runBlocking {
        val result = SubscriptionImporter().import("Test", "relative/path", "")
        assertEquals("Некорректный адрес подписки", result.exceptionOrNull()?.message)
    }

    @Test
    fun unsupportedSubscriptionSchemeHasRussianValidationError() = runBlocking {
        val result = SubscriptionImporter().import("Test", "ftp://example.com/subscription", "")
        assertEquals("Нужна HTTP(S)-ссылка", result.exceptionOrNull()?.message)
    }
}
