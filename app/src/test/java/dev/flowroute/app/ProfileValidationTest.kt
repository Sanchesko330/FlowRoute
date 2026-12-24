package dev.flowroute.app

import dev.flowroute.app.data.ProfilePart
import dev.flowroute.app.data.ProfilePartType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileValidationTest {
    @Test
    fun `accepts supported profile structures`() {
        val supported = listOf(
            listOf(ProfilePart(ProfilePartType.QWDTT)),
            listOf(ProfilePart(ProfilePartType.GROUP, "group")),
            listOf(ProfilePart(ProfilePartType.SERVER, "server")),
            listOf(
                ProfilePart(ProfilePartType.QWDTT),
                ProfilePart(ProfilePartType.SERVER, "server"),
                ProfilePart(ProfilePartType.WIREGUARD, "wireguard"),
            ),
        )

        supported.forEach { parts -> assertNull(profileStructureError(parts)) }
    }

    @Test
    fun `rejects qwdtt after another link`() {
        val error = profileStructureError(listOf(
            ProfilePart(ProfilePartType.SERVER, "server"),
            ProfilePart(ProfilePartType.QWDTT),
        ))

        assertEquals("QWDTT может быть только первым звеном цепочки", error)
    }

    @Test
    fun `rejects repeated qwdtt link`() {
        val error = profileStructureError(listOf(
            ProfilePart(ProfilePartType.QWDTT),
            ProfilePart(ProfilePartType.QWDTT),
        ))

        assertEquals("QWDTT может быть только первым звеном цепочки", error)
    }

    @Test
    fun `rejects group inside a chain`() {
        val error = profileStructureError(listOf(
            ProfilePart(ProfilePartType.GROUP, "group"),
            ProfilePart(ProfilePartType.SERVER, "server"),
        ))

        assertEquals("Группа серверов должна быть единственным звеном профиля", error)
    }

    @Test
    fun `requires target for every non qwdtt link`() {
        val error = profileStructureError(listOf(ProfilePart(ProfilePartType.WIREGUARD)))

        assertEquals("Выберите сервер, конфиг или группу для каждого звена", error)
    }
}
