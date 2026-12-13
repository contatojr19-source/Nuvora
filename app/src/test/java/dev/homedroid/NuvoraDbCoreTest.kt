package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class NuvoraDbCoreTest {
    @Test fun namesAreValidated() {
        for (good in listOf("foto.jpg", "Minhas Fotos", "filme (2024).mkv", "a", "a".repeat(255), ".oculto", "nome..duplo", "traço—çã"))
            assertNull(good, NuvoraDbCore.validateName(good))

        assertEquals("O nome não pode ficar vazio", NuvoraDbCore.validateName(""))
        assertEquals("O nome não pode ficar vazio", NuvoraDbCore.validateName("   "))
        assertEquals("O nome não pode ser . nem ..", NuvoraDbCore.validateName("."))
        assertEquals("O nome não pode ser . nem ..", NuvoraDbCore.validateName(".."))
        assertEquals("O nome não pode conter /", NuvoraDbCore.validateName("a/b"))
        assertEquals("O nome não pode conter /", NuvoraDbCore.validateName("/absoluto"))
        assertEquals("O nome não pode conter caracteres de controle", NuvoraDbCore.validateName("a\u0000b"))
        assertEquals("O nome não pode conter caracteres de controle", NuvoraDbCore.validateName("a\nb"))
        assertEquals("O nome não pode conter caracteres de controle", NuvoraDbCore.validateName("a\tb"))
        assertEquals("O nome é longo demais (máximo 255 caracteres)", NuvoraDbCore.validateName("a".repeat(256)))
    }

    @Test fun pagesAreClamped() {
        assertEquals(NuvoraDbCore.Page(50, 0), NuvoraDbCore.page(null, null))
        assertEquals(NuvoraDbCore.Page(200, 0), NuvoraDbCore.page(500, -3))
        assertEquals(NuvoraDbCore.Page(1, 5), NuvoraDbCore.page(0, 5))
        assertEquals(NuvoraDbCore.Page(200, 10), NuvoraDbCore.page(200, 10))
        assertEquals(NuvoraDbCore.Page(25, 0), NuvoraDbCore.page(25, null))
        assertEquals(NuvoraDbCore.Page(50, 0), NuvoraDbCore.page(null, -1))
    }

    @Test fun likeTermsAreEscaped() {
        assertEquals("plain", NuvoraDbCore.escapeLike("plain"))
        assertEquals("100\\%\\_x\\\\y", NuvoraDbCore.escapeLike("100%_x\\y"))
        assertEquals("%a\\%b%", NuvoraDbCore.likePattern("a%b"))
        assertEquals("%%", NuvoraDbCore.likePattern(""))
        assertEquals("%\\_início\\_%", NuvoraDbCore.likePattern("_início_"))
        // Sem escape, "_" casaria qualquer caractere e "%" casaria tudo.
        assertNotEquals("%_%", NuvoraDbCore.likePattern("_"))
    }

    @Test fun quotaReservation() {
        // Quota 0 = sem quota (admin): cabe qualquer tamanho.
        assertTrue(NuvoraDbCore.canReserve(0, 0, Long.MAX_VALUE))
        assertTrue(NuvoraDbCore.canReserve(1234, 0, 9999))
        // Cabe exatamente no limite, mas não um byte além.
        assertTrue(NuvoraDbCore.canReserve(90, 100, 10))
        assertFalse(NuvoraDbCore.canReserve(90, 100, 11))
        assertTrue(NuvoraDbCore.canReserve(100, 100, 0))
        assertFalse(NuvoraDbCore.canReserve(150, 100, 0))
        // Valores negativos nunca cabem.
        assertFalse(NuvoraDbCore.canReserve(-1, 100, 1))
        assertFalse(NuvoraDbCore.canReserve(0, 100, -1))
        assertFalse(NuvoraDbCore.canReserve(0, -5, 1))
        // Perto de Long.MAX_VALUE não pode estourar a soma.
        assertTrue(NuvoraDbCore.canReserve(Long.MAX_VALUE - 5, Long.MAX_VALUE, 5))
        assertFalse(NuvoraDbCore.canReserve(Long.MAX_VALUE - 5, Long.MAX_VALUE, 6))
    }

    @Test fun remainingQuota() {
        assertEquals(70L, NuvoraDbCore.remainingBytes(30, 100))
        assertEquals(0L, NuvoraDbCore.remainingBytes(100, 100))
        assertEquals(0L, NuvoraDbCore.remainingBytes(150, 100))
        assertNull(NuvoraDbCore.remainingBytes(0, 0))
        assertNull(NuvoraDbCore.remainingBytes(9999, 0))
    }

    @Test fun reservedUploadsSumSaturates() {
        assertEquals(0L, NuvoraDbCore.sumReserved(emptyList()))
        assertEquals(30L, NuvoraDbCore.sumReserved(listOf(10, 20)))
        assertEquals(Long.MAX_VALUE, NuvoraDbCore.sumReserved(listOf(Long.MAX_VALUE, 1)))
        assertEquals(Long.MAX_VALUE, NuvoraDbCore.sumReserved(listOf(Long.MAX_VALUE - 1, 5)))
        assertThrows(IllegalArgumentException::class.java) { NuvoraDbCore.sumReserved(listOf(10, -1)) }
    }

    @Test fun emailsAreNormalized() {
        assertEquals("ze@exemplo.com", NuvoraDbCore.normalizeEmail("  Ze@Exemplo.COM "))
        assertEquals("a@b.c", NuvoraDbCore.normalizeEmail("a@b.c"))
        assertEquals("", NuvoraDbCore.normalizeEmail("   "))
    }
}
