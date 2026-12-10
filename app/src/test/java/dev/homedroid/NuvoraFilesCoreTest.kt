package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class NuvoraFilesCoreTest {
    private val root = "Nuvora/user-1"

    @Test fun resolveJoinsInsideRoot() {
        assertEquals("$root/fotos/2026", NuvoraFilesCore.resolveStoragePath(root, "fotos", "2026"))
        assertEquals("$root/fotos", NuvoraFilesCore.resolveStoragePath(root, "fotos/"))
        assertEquals(root, NuvoraFilesCore.resolveStoragePath(root))
        // "." e segmentos vazios são ignorados; ".." volta só dentro do que foi somado.
        assertEquals("$root/b", NuvoraFilesCore.resolveStoragePath(root, "a/../b"))
        assertEquals("$root/b", NuvoraFilesCore.resolveStoragePath(root, "./b"))
    }

    @Test fun resolveRejectsTraversal() {
        assertNull(NuvoraFilesCore.resolveStoragePath(root, "../etc"))
        assertNull(NuvoraFilesCore.resolveStoragePath(root, "a/../../b"))
        assertNull(NuvoraFilesCore.resolveStoragePath(root, ".."))
        assertNull(NuvoraFilesCore.resolveStoragePath(root, "fotos", "..", "..", "x"))
        // ".." no começo da raiz também não vale.
        assertNull(NuvoraFilesCore.resolveStoragePath("../Nuvora", "fotos"))
        assertNull(NuvoraFilesCore.resolveStoragePath("Nuvora/../etc", "fotos"))
    }

    @Test fun resolveRejectsAbsoluteAndNul() {
        assertNull(NuvoraFilesCore.resolveStoragePath(root, "/etc/passwd"))
        assertNull(NuvoraFilesCore.resolveStoragePath(root, "a\u0000b"))
        assertNull(NuvoraFilesCore.resolveStoragePath("Nuvora\u0000x", "fotos"))
        assertNull(NuvoraFilesCore.resolveStoragePath("", "fotos"))
    }

    @Test fun validNames() {
        assertTrue(NuvoraFilesCore.validateName("foto.jpg"))
        assertTrue(NuvoraFilesCore.validateName("Minha Pasta 2026"))
        assertTrue(NuvoraFilesCore.validateName(".oculto"))
        assertTrue(NuvoraFilesCore.validateName("a".repeat(255)))
    }

    @Test fun invalidNames() {
        assertFalse(NuvoraFilesCore.validateName(""))
        assertFalse(NuvoraFilesCore.validateName("   "))
        assertFalse(NuvoraFilesCore.validateName("."))
        assertFalse(NuvoraFilesCore.validateName(".."))
        assertFalse(NuvoraFilesCore.validateName("a/b"))
        assertFalse(NuvoraFilesCore.validateName("a\u0000b"))
        assertFalse(NuvoraFilesCore.validateName("a".repeat(256)))
        assertFalse(NuvoraFilesCore.validateName("nome\tcom\ttab"))
    }

    @Test fun trashOnlyWhenNotTrashed() {
        assertTrue(NuvoraFilesCore.canTrash(null))
        assertFalse(NuvoraFilesCore.canTrash(1_000L))
    }

    @Test fun restoreWithoutParentGoesToRoot() {
        val trashedAt = 1_000L
        // Sem pai, restaurar continua permitido — o destino é a raiz.
        assertTrue(NuvoraFilesCore.canRestore(trashedAt, parentExists = false))
        assertTrue(NuvoraFilesCore.canRestore(trashedAt, parentExists = true))
        assertNull(NuvoraFilesCore.restoreParentId("parent-1", parentExists = false))
        assertEquals("parent-1", NuvoraFilesCore.restoreParentId("parent-1", parentExists = true))
        // Fora da lixeira não há o que restaurar.
        assertFalse(NuvoraFilesCore.canRestore(null, parentExists = true))
    }

    @Test fun retentionExpiresAfter30Days() {
        val now = 1_000_000_000_000L
        val day = 24L * 60 * 60 * 1000
        assertFalse(NuvoraFilesCore.isRetentionExpired(now - 29 * day, now))
        assertFalse(NuvoraFilesCore.isRetentionExpired(now - 30 * day, now))
        assertTrue(NuvoraFilesCore.isRetentionExpired(now - 30 * day - 1, now))
        assertTrue(NuvoraFilesCore.isRetentionExpired(now - 31 * day, now))
        assertFalse(NuvoraFilesCore.isRetentionExpired(null, now))
        // Retenção configurável: 7 dias expira antes.
        assertTrue(NuvoraFilesCore.isRetentionExpired(now - 8 * day, now, retentionDays = 7))
        assertFalse(NuvoraFilesCore.isRetentionExpired(now - 6 * day, now, retentionDays = 7))
    }

    @Test fun moveIntoItselfIsForbidden() {
        // Pasta para dentro de si mesma.
        assertFalse(NuvoraFilesCore.canMove("f1", "f1", listOf("root")))
        // Pasta para dentro de um descendente dela (f3 está dentro de f1).
        assertFalse(NuvoraFilesCore.canMove("f1", "f3", listOf("root", "f1")))
        // Para outra pasta qualquer, ou para a raiz, pode.
        assertTrue(NuvoraFilesCore.canMove("f1", "f2", listOf("root")))
        assertTrue(NuvoraFilesCore.canMove("f1", null, emptyList()))
        // Para o pai direto também pode.
        assertTrue(NuvoraFilesCore.canMove("f1", "root", emptyList()))
    }

    @Test fun isDescendantOf() {
        assertTrue(NuvoraFilesCore.isDescendantOf("f3", "f1", listOf("root", "f1")))
        assertTrue(NuvoraFilesCore.isDescendantOf("f1", "f1", listOf("root")))
        assertFalse(NuvoraFilesCore.isDescendantOf("f2", "f1", listOf("root")))
        assertFalse(NuvoraFilesCore.isDescendantOf("f1", "f2", listOf("root")))
    }

    @Test fun dedupOnlyWithinSameAccount() {
        val sha = "a".repeat(64)
        assertTrue(NuvoraFilesCore.checkDuplicate(sha, sha, ownerMatch = true))
        // Mesmo hash, outro dono: não é duplicata — e nunca se revela o arquivo alheio.
        assertFalse(NuvoraFilesCore.checkDuplicate(sha, sha, ownerMatch = false))
        assertFalse(NuvoraFilesCore.checkDuplicate("b".repeat(64), sha, ownerMatch = true))
        assertFalse(NuvoraFilesCore.checkDuplicate(null, sha, ownerMatch = true))
        assertFalse(NuvoraFilesCore.checkDuplicate(sha, "", ownerMatch = true))
    }

    @Test fun photoAndVideoMimes() {
        assertTrue(NuvoraFilesCore.isPhotoMime("image/jpeg"))
        assertTrue(NuvoraFilesCore.isPhotoMime("image/png"))
        assertTrue(NuvoraFilesCore.isPhotoMime("image/heic"))
        assertTrue(NuvoraFilesCore.isPhotoMime("IMAGE/WEBP"))
        assertFalse(NuvoraFilesCore.isPhotoMime("image/svg+xml"))
        assertFalse(NuvoraFilesCore.isPhotoMime("video/mp4"))
        assertFalse(NuvoraFilesCore.isPhotoMime(null))
        assertTrue(NuvoraFilesCore.isVideoMime("video/mp4"))
        assertTrue(NuvoraFilesCore.isVideoMime("video/quicktime"))
        assertFalse(NuvoraFilesCore.isVideoMime("image/jpeg"))
        assertFalse(NuvoraFilesCore.isVideoMime(null))
    }
}
