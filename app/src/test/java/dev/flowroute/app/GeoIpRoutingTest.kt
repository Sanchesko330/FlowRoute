package dev.flowroute.app

import dev.flowroute.app.data.GeoIpRouting
import org.junit.Assert.assertEquals
import org.junit.Test

class GeoIpRoutingTest {
    @Test
    fun readsCountryFlagFromServerName() {
        assertEquals("DE", GeoIpRouting.countryFromName("🇩🇪 Германия #1 | 25 ms"))
        assertEquals("NL", GeoIpRouting.countryFromName("proxy 🇳🇱 Amsterdam"))
        assertEquals("", GeoIpRouting.countryFromName("Germany · Frankfurt"))
    }

    @Test
    fun acceptsOnlyTwoLetterIsoCountryCodes() {
        assertEquals("DE", GeoIpRouting.normalize(" de "))
        assertEquals("", GeoIpRouting.normalize("ZZ"))
        assertEquals("", GeoIpRouting.normalize("DEU"))
    }
}
