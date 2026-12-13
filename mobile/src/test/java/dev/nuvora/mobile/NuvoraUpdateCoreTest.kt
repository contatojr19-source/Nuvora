package dev.nuvora.mobile

import org.junit.Assert.*
import org.junit.Test

class NuvoraUpdateCoreTest {
    private val manifest = """
        {"servidor":{"versao":"1.3.0","build":13000,"url":"https://exemplo.test/nuvora-servidor.apk","notas":"Novidades"},
         "celular":{"versao":"1.1.0","build":11000,"url":"https://exemplo.test/nuvora-celular.apk","notas":""}}
    """.trimIndent()

    @Test fun parsesManifest() {
        val parsed = NuvoraUpdateCore.parseManifest(manifest)!!
        assertEquals("1.3.0", parsed.servidor!!.version)
        assertEquals(13000L, parsed.servidor.build)
        assertEquals("Novidades", parsed.servidor.notes)
        assertEquals("1.1.0", parsed.celular!!.version)
    }

    @Test fun malformedManifestIsNullAndBadEntriesAreDropped() {
        assertNull(NuvoraUpdateCore.parseManifest("não é json"))
        assertNull(NuvoraUpdateCore.parseManifest("<html>404</html>"))
        // Sem URL HTTPS ou sem versão legível: entrada ignorada, sem aviso.
        val http = NuvoraUpdateCore.parseManifest(
            """{"servidor":{"versao":"9.9.9","build":99000,"url":"http://exemplo.test/a.apk"}}""",
        )!!
        assertNull(http.servidor)
        val semVersao = NuvoraUpdateCore.parseManifest(
            """{"celular":{"versao":"abc","url":"https://exemplo.test/a.apk"}}""",
        )!!
        assertNull(semVersao.celular)
        // Um lado pode faltar sem derrubar o outro.
        val soCelular = NuvoraUpdateCore.parseManifest(
            """{"celular":{"versao":"1.1.0","build":11000,"url":"https://exemplo.test/a.apk"}}""",
        )!!
        assertNull(soCelular.servidor)
        assertNotNull(soCelular.celular)
    }

    @Test fun buildDecidesWhenBothSidesHaveIt() {
        val release = NuvoraUpdateCore.Release("1.2.0", 12010, "https://exemplo.test/a.apk", "")
        assertTrue(NuvoraUpdateCore.isNewer(release, "1.2.0", 12000))
        assertFalse(NuvoraUpdateCore.isNewer(release, "1.2.0", 12010))
        assertFalse(NuvoraUpdateCore.isNewer(release, "1.9.9", 13000))
    }

    @Test fun versionDecidesWithoutBuild() {
        val release = NuvoraUpdateCore.Release("1.10.0", 0, "https://exemplo.test/a.apk", "")
        assertTrue(NuvoraUpdateCore.isNewer(release, "1.9.0", 0))
        assertFalse(NuvoraUpdateCore.isNewer(release, "1.10.0", 0))
        // Servidor antigo, sem build no status: compara pela versão.
        assertTrue(NuvoraUpdateCore.isNewer(
            NuvoraUpdateCore.Release("1.3.0", 13000, "https://exemplo.test/a.apk", ""), "1.2.0", 0,
        ))
        // Instalada desconhecida nunca avisa.
        assertFalse(NuvoraUpdateCore.isNewer(release, "", 0))
    }

    @Test fun finalReleaseBeatsItsBeta() {
        assertTrue(NuvoraUpdateCore.compareVersions("1.0.0", "1.0.0-beta") > 0)
        assertTrue(NuvoraUpdateCore.compareVersions("0.9.10-beta", "0.9.9-beta") > 0)
        assertEquals(0, NuvoraUpdateCore.compareVersions("1.2.0", "1.2.0"))
    }

    @Test fun checksAtMostOnceADayUnlessForced() {
        val now = 10 * NuvoraUpdateCore.CHECK_EVERY_MS
        assertTrue(NuvoraUpdateCore.shouldCheck(0, now))
        assertFalse(NuvoraUpdateCore.shouldCheck(now - 3600_000, now))
        assertTrue(NuvoraUpdateCore.shouldCheck(now - NuvoraUpdateCore.CHECK_EVERY_MS, now))
        assertTrue(NuvoraUpdateCore.shouldCheck(now, now, force = true))
    }

    @Test fun snoozeHidesOnlyThatVersionForAWeek() {
        val now = 100 * NuvoraUpdateCore.SNOOZE_MS
        val release = NuvoraUpdateCore.Release("1.3.0", 13000, "https://exemplo.test/a.apk", "")
        val until = now + NuvoraUpdateCore.SNOOZE_MS
        assertFalse(NuvoraUpdateCore.shouldNotify(release, "1.2.0", 12000, 13000, "1.3.0", until, now))
        // Prazo vencido: avisa de novo.
        assertTrue(NuvoraUpdateCore.shouldNotify(release, "1.2.0", 12000, 13000, "1.3.0", until, until))
        // Versão ainda mais nova não fica escondida pelo lembrar-depois anterior.
        val newer = release.copy(version = "1.4.0", build = 14000)
        assertTrue(NuvoraUpdateCore.shouldNotify(newer, "1.2.0", 12000, 13000, "1.3.0", until, now))
        // Já atualizado: nunca avisa.
        assertFalse(NuvoraUpdateCore.shouldNotify(release, "1.3.0", 13000, 0, "", 0, now))
        assertFalse(NuvoraUpdateCore.shouldNotify(null, "1.2.0", 12000, 0, "", 0, now))
    }
}
