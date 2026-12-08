package dev.flowroute.app.data

import java.util.Locale

object GeoIpRouting {
    private val isoCountries = Locale.getISOCountries().toSet()

    fun countryFromName(name: String): String {
        var index = 0
        while (index < name.length - 1) {
            val first = name.codePointAt(index)
            if (first in REGIONAL_INDICATOR_A..REGIONAL_INDICATOR_Z) {
                val second = name.codePointAt(index + Character.charCount(first))
                if (second in REGIONAL_INDICATOR_A..REGIONAL_INDICATOR_Z) {
                    val country = "${toLetter(first)}${toLetter(second)}"
                    if (normalize(country).isNotEmpty()) return country
                }
            }
            index += Character.charCount(first)
        }
        return ""
    }

    fun normalize(code: String): String {
        val country = code.trim().uppercase(Locale.ROOT)
        return if (country.length == 2 && country in isoCountries) country else ""
    }

    private fun toLetter(indicator: Int): Char = ('A'.code + indicator - REGIONAL_INDICATOR_A).toChar()
    private const val REGIONAL_INDICATOR_A = 0x1F1E6
    private const val REGIONAL_INDICATOR_Z = 0x1F1FF
}
