package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class NuvoraAuthCoreTest {
    @Test fun hashVerifiesRightPasswordAndRejectsWrongOne() {
        val stored = NuvoraAuthCore.hashPassword("senha-forte-123")
        assertTrue(NuvoraAuthCore.verifyPassword("senha-forte-123", stored))
        assertFalse(NuvoraAuthCore.verifyPassword("senha-forte-124", stored))
        assertFalse(NuvoraAuthCore.verifyPassword("", stored))
    }

    @Test fun hashIsSaltedAndStoresIterations() {
        val a = NuvoraAuthCore.hashPassword("mesma-senha")
        val b = NuvoraAuthCore.hashPassword("mesma-senha")
        assertNotEquals(a, b)
        assertTrue(a.startsWith("${NuvoraAuthCore.PASSWORD_ITERATIONS}:"))
        assertEquals(3, a.split(':').size)
        assertTrue(NuvoraAuthCore.verifyPassword("mesma-senha", a))
        assertTrue(NuvoraAuthCore.verifyPassword("mesma-senha", b))
    }

    @Test fun invalidStoredHashNeverThrows() {
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", ""))
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", "lixo"))
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", "1:2"))
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", "1:2:3:4"))
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", "abc:not-base64!:not-base64!"))
        assertFalse(NuvoraAuthCore.verifyPassword("qualquer", "0:AAAAAAAAAAAAAAAAAAAAAA==:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
    }

    @Test fun emailNormalization() {
        assertEquals("ze@exemplo.com", NuvoraAuthCore.normalizeEmail("  Ze@Exemplo.COM "))
        assertEquals("a@b.co", NuvoraAuthCore.normalizeEmail("a@b.co"))
    }

    @Test fun emailValidation() {
        assertTrue(NuvoraAuthCore.validateEmail("ze@exemplo.com"))
        assertTrue(NuvoraAuthCore.validateEmail("  Ze.Rubens+novelas@Exemplo.COM.BR "))
        assertTrue(NuvoraAuthCore.validateEmail("a@b.co"))
        assertFalse(NuvoraAuthCore.validateEmail(""))
        assertFalse(NuvoraAuthCore.validateEmail("sem-arroba"))
        assertFalse(NuvoraAuthCore.validateEmail("sem-dominio@"))
        assertFalse(NuvoraAuthCore.validateEmail("@sem-local.com"))
        assertFalse(NuvoraAuthCore.validateEmail("dois@@arrobas.com"))
        assertFalse(NuvoraAuthCore.validateEmail("sem-tld@exemplo"))
        assertFalse(NuvoraAuthCore.validateEmail("espaco dentro@exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail(".comeca-com-ponto@exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail("termina-com-ponto.@exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail("dois..pontos@exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail("usuario@exemplo..com"))
        assertFalse(NuvoraAuthCore.validateEmail("usuario@-exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail("usuario@exemplo-.com"))
        assertFalse(NuvoraAuthCore.validateEmail("a".repeat(65) + "@exemplo.com"))
        assertFalse(NuvoraAuthCore.validateEmail("a@" + "b".repeat(250) + ".com"))
    }

    @Test fun passwordValidationAdminMinimum() {
        val min = NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH
        assertEquals(12, min)
        assertTrue(NuvoraAuthCore.validatePassword("123456789012", min).isEmpty())
        assertTrue(NuvoraAuthCore.validatePassword("senha bem longa e forte", min).isEmpty())
        assertEquals(1, NuvoraAuthCore.validatePassword("12345678901", min).size)
        assertEquals(1, NuvoraAuthCore.validatePassword("", min).size)
    }

    @Test fun passwordValidationGuestMinimum() {
        val min = NuvoraAuthCore.GUEST_MIN_PASSWORD_LENGTH
        assertEquals(8, min)
        assertTrue(NuvoraAuthCore.validatePassword("12345678", min).isEmpty())
        assertEquals(1, NuvoraAuthCore.validatePassword("1234567", min).size)
        // A senha de 8 caracteres do convidado não passa no mínimo do admin.
        assertEquals(1, NuvoraAuthCore.validatePassword("12345678", NuvoraAuthCore.ADMIN_MIN_PASSWORD_LENGTH).size)
    }

    @Test fun passwordValidationLimitsAndControlChars() {
        assertTrue(NuvoraAuthCore.validatePassword("a".repeat(128)).isEmpty())
        assertEquals(1, NuvoraAuthCore.validatePassword("a".repeat(129)).size)
        assertEquals(1, NuvoraAuthCore.validatePassword("senha\tcom-tab").size)
        assertEquals(1, NuvoraAuthCore.validatePassword("senha\u0007com-controle").size)
        // Curta e com controle acumula os dois erros.
        assertEquals(2, NuvoraAuthCore.validatePassword("cur\u0001ta").size)
    }

    @Test fun nameValidation() {
        assertTrue(NuvoraAuthCore.validateName("Helena Duarte"))
        assertTrue(NuvoraAuthCore.validateName("Zé"))
        assertTrue(NuvoraAuthCore.validateName("a".repeat(64)))
        assertFalse(NuvoraAuthCore.validateName(""))
        assertFalse(NuvoraAuthCore.validateName("   "))
        assertFalse(NuvoraAuthCore.validateName("a".repeat(65)))
        assertFalse(NuvoraAuthCore.validateName("nome\tcom-tab"))
        assertFalse(NuvoraAuthCore.validateName("nome\u0007com-controle"))
    }

    @Test fun tokensAreUniqueHexAndHashMatches() {
        val a = NuvoraAuthCore.newToken()
        val b = NuvoraAuthCore.newToken()
        assertNotEquals(a, b)
        assertEquals(64, a.length)
        assertTrue(Regex("[0-9a-f]{64}").matches(a))
        // SHA-256 conhecido: sha256("abc").
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            NuvoraAuthCore.sha256Hex("abc"),
        )
        assertEquals(64, NuvoraAuthCore.sha256Hex(a).length)
        assertEquals(NuvoraAuthCore.sha256Hex(a), NuvoraAuthCore.sha256Hex(a))
        assertNotEquals(NuvoraAuthCore.sha256Hex(a), NuvoraAuthCore.sha256Hex(b))
    }

    @Test fun canAccessOwnerAlways() {
        assertTrue(NuvoraAuthCore.canAccess("u1", "member", "u1", null))
        assertTrue(NuvoraAuthCore.canAccess("u1", "admin", "u1", null))
    }

    @Test fun canAccessSharedPermissions() {
        assertTrue(NuvoraAuthCore.canAccess("u2", "member", "u1", "view"))
        assertTrue(NuvoraAuthCore.canAccess("u2", "member", "u1", "download"))
        // Compartilhamento explícito também vale para o admin.
        assertTrue(NuvoraAuthCore.canAccess("u2", "admin", "u1", "view"))
    }

    @Test fun canAccessOtherUserWithoutShare() {
        assertFalse(NuvoraAuthCore.canAccess("u2", "member", "u1", null))
        assertFalse(NuvoraAuthCore.canAccess("u2", "member", "u1", "edit"))
        assertFalse(NuvoraAuthCore.canAccess("u2", "member", "u1", ""))
    }

    @Test fun canAccessAdminHasNoAutomaticAccessToPrivateFile() {
        assertFalse(NuvoraAuthCore.canAccess("admin1", "admin", "u1", null))
        assertFalse(NuvoraAuthCore.canAccess("admin1", "admin", "u1", "edit"))
    }

    @Test fun fileNameValidation() {
        assertTrue(NuvoraAuthCore.validateFileName("foto.jpg"))
        assertTrue(NuvoraAuthCore.validateFileName("minha pasta"))
        assertTrue(NuvoraAuthCore.validateFileName("a".repeat(255)))
        assertFalse(NuvoraAuthCore.validateFileName(""))
        assertFalse(NuvoraAuthCore.validateFileName("."))
        assertFalse(NuvoraAuthCore.validateFileName(".."))
        assertFalse(NuvoraAuthCore.validateFileName("pasta/arquivo"))
        assertFalse(NuvoraAuthCore.validateFileName("nome\u0000com-nul"))
        assertFalse(NuvoraAuthCore.validateFileName("a".repeat(256)))
    }

    @Test fun validityConstants() {
        assertEquals(7 * 24 * 3600_000L, NuvoraAuthCore.INVITE_VALIDITY_MS)
        assertEquals(30 * 24 * 3600_000L, NuvoraAuthCore.SESSION_VALIDITY_MS)
        assertEquals(210_000, NuvoraAuthCore.PASSWORD_ITERATIONS)
    }
}
