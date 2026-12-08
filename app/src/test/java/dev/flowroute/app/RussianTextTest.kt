package dev.flowroute.app

import dev.flowroute.app.data.ruCount
import org.junit.Assert.assertEquals
import org.junit.Test

class RussianTextTest {
    @Test
    fun selectsRussianPluralForms() {
        assertEquals("1 сервер", ruCount(1, "сервер", "сервера", "серверов"))
        assertEquals("2 сервера", ruCount(2, "сервер", "сервера", "серверов"))
        assertEquals("5 серверов", ruCount(5, "сервер", "сервера", "серверов"))
        assertEquals("11 серверов", ruCount(11, "сервер", "сервера", "серверов"))
        assertEquals("21 сервер", ruCount(21, "сервер", "сервера", "серверов"))
        assertEquals("101 сервер", ruCount(101, "сервер", "сервера", "серверов"))
        assertEquals("111 серверов", ruCount(111, "сервер", "сервера", "серверов"))
    }
}
