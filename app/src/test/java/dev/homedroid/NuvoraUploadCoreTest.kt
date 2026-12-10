package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class NuvoraUploadCoreTest {
    private val hour = 60L * 60 * 1000
    private val fat32Max = NuvoraUploadCore.FAT32_MAX_FILE_BYTES

    @Test fun validChunkReturnsNull() {
        assertNull(NuvoraUploadCore.validateChunk(0, 0, 100, 1000))
        // Chunk que completa exatamente o total é válido.
        assertNull(NuvoraUploadCore.validateChunk(900, 900, 100, 1000))
    }

    @Test fun offsetMismatch() {
        assertEquals(
            NuvoraUploadCore.ERR_OFFSET_MISMATCH,
            NuvoraUploadCore.validateChunk(100, 0, 100, 1000),
        )
        assertEquals(
            NuvoraUploadCore.ERR_OFFSET_MISMATCH,
            NuvoraUploadCore.validateChunk(0, 100, 100, 1000),
        )
    }

    @Test fun chunkBeyondTotal() {
        assertEquals(
            NuvoraUploadCore.ERR_CHUNK_BEYOND_TOTAL,
            NuvoraUploadCore.validateChunk(900, 900, 101, 1000),
        )
        assertEquals(
            NuvoraUploadCore.ERR_CHUNK_BEYOND_TOTAL,
            NuvoraUploadCore.validateChunk(1000, 1000, 1, 1000),
        )
    }

    @Test fun invalidOffsetsAndLengths() {
        assertEquals(
            NuvoraUploadCore.ERR_INVALID_OFFSET,
            NuvoraUploadCore.validateChunk(-1, 0, 100, 1000),
        )
        assertEquals(
            NuvoraUploadCore.ERR_INVALID_OFFSET,
            NuvoraUploadCore.validateChunk(0, -1, 100, 1000),
        )
        assertEquals(
            NuvoraUploadCore.ERR_INVALID_CHUNK_LENGTH,
            NuvoraUploadCore.validateChunk(0, 0, 0, 1000),
        )
    }

    @Test fun createValid() {
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = 100, quotaBytes = 1000, usedBytes = 100,
            reservedBytes = 0, freeBytes = 10_000, maxFileBytes = fat32Max,
        )
        assertTrue(errors.isEmpty())
    }

    @Test fun createRejectsNonPositiveTotal() {
        for (total in listOf(0L, -5L)) {
            assertEquals(
                listOf(NuvoraUploadCore.ERR_INVALID_TOTAL),
                NuvoraUploadCore.validateCreate(
                    totalBytes = total, quotaBytes = 0, usedBytes = 0,
                    reservedBytes = 0, freeBytes = 10_000, maxFileBytes = fat32Max,
                ),
            )
        }
    }

    @Test fun createRejectsFileAboveLimit() {
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = fat32Max + 1, quotaBytes = 0, usedBytes = 0,
            reservedBytes = 0, freeBytes = Long.MAX_VALUE, maxFileBytes = fat32Max,
        )
        assertEquals(listOf(NuvoraUploadCore.ERR_FILE_TOO_LARGE), errors)
        // Exatamente no limite passa.
        assertTrue(
            NuvoraUploadCore.validateCreate(
                totalBytes = fat32Max, quotaBytes = 0, usedBytes = 0,
                reservedBytes = 0, freeBytes = Long.MAX_VALUE, maxFileBytes = fat32Max,
            ).isEmpty()
        )
    }

    @Test fun createQuotaExceededCountsReservedSessions() {
        // Usado 950 + reservado 40 + novo 100 > quota 1000.
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = 100, quotaBytes = 1000, usedBytes = 950,
            reservedBytes = 40, freeBytes = 10_000, maxFileBytes = fat32Max,
        )
        assertTrue(errors.contains(NuvoraUploadCore.ERR_QUOTA_EXCEEDED))
        // Sem o reservado, o mesmo upload caberia.
        val ok = NuvoraUploadCore.validateCreate(
            totalBytes = 50, quotaBytes = 1000, usedBytes = 950,
            reservedBytes = 0, freeBytes = 10_000, maxFileBytes = fat32Max,
        )
        assertTrue(ok.isEmpty())
    }

    @Test fun createQuotaZeroIsUnlimited() {
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = 1_000_000, quotaBytes = 0, usedBytes = Long.MAX_VALUE / 2,
            reservedBytes = 0, freeBytes = 10_000_000, maxFileBytes = Long.MAX_VALUE,
        )
        assertFalse(errors.contains(NuvoraUploadCore.ERR_QUOTA_EXCEEDED))
    }

    @Test fun createNotEnoughFreeSpace() {
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = 100, quotaBytes = 0, usedBytes = 0,
            reservedBytes = 0, freeBytes = 99, maxFileBytes = fat32Max,
        )
        assertEquals(listOf(NuvoraUploadCore.ERR_NOT_ENOUGH_SPACE), errors)
    }

    @Test fun createReportsSeveralErrorsAtOnce() {
        val errors = NuvoraUploadCore.validateCreate(
            totalBytes = fat32Max + 1, quotaBytes = 100, usedBytes = 90,
            reservedBytes = 0, freeBytes = 10, maxFileBytes = fat32Max,
        )
        assertEquals(
            listOf(
                NuvoraUploadCore.ERR_FILE_TOO_LARGE,
                NuvoraUploadCore.ERR_QUOTA_EXCEEDED,
                NuvoraUploadCore.ERR_NOT_ENOUGH_SPACE,
            ),
            errors,
        )
    }

    @Test fun tempFileNames() {
        assertEquals("abc-123.part", NuvoraUploadCore.tempFileName("abc-123"))
        assertTrue(NuvoraUploadCore.isTempFile("abc-123.part"))
        assertFalse(NuvoraUploadCore.isTempFile("abc-123.txt"))
        assertFalse(NuvoraUploadCore.isTempFile("foto.jpg"))
        assertFalse(NuvoraUploadCore.isTempFile(".part"))
    }

    @Test fun expirationAfter24hWithoutPatch() {
        val now = 1_000_000_000_000L
        assertFalse(NuvoraUploadCore.isExpired(now - 23 * hour, now))
        assertFalse(NuvoraUploadCore.isExpired(now - 24 * hour, now))
        assertTrue(NuvoraUploadCore.isExpired(now - 24 * hour - 1, now))
        assertTrue(NuvoraUploadCore.isExpired(now - 25 * hour, now))
    }

    @Test fun abandonedAfter7DaysSinceCreate() {
        val now = 1_000_000_000_000L
        assertFalse(NuvoraUploadCore.isAbandoned(now - 6 * 24 * hour, now))
        assertFalse(NuvoraUploadCore.isAbandoned(now - 7 * 24 * hour, now))
        assertTrue(NuvoraUploadCore.isAbandoned(now - 7 * 24 * hour - 1, now))
        // Sessão ativa (PATCH recente) mas criada há mais de 7 dias também expirou.
        assertTrue(NuvoraUploadCore.isSessionExpired(now - 8 * 24 * hour, now - hour, now))
        assertFalse(NuvoraUploadCore.isSessionExpired(now - hour, now - hour, now))
    }

    @Test fun concurrencyLimits() {
        assertTrue(NuvoraUploadCore.canStartUpload(0, 0))
        assertTrue(NuvoraUploadCore.canStartUpload(1, 3))
        // 2 por usuário é o teto.
        assertFalse(NuvoraUploadCore.canStartUpload(2, 2))
        // 4 no total é o teto, mesmo com o usuário abaixo do dele.
        assertFalse(NuvoraUploadCore.canStartUpload(1, 4))
        assertFalse(NuvoraUploadCore.canStartUpload(0, 4))
    }

    @Test fun fat32DetectionAndLimit() {
        assertTrue(NuvoraUploadCore.isFat32("vfat"))
        assertTrue(NuvoraUploadCore.isFat32("FAT32"))
        assertTrue(NuvoraUploadCore.isFat32("fat16"))
        assertFalse(NuvoraUploadCore.isFat32("exfat"))
        assertFalse(NuvoraUploadCore.isFat32("ext4"))
        assertFalse(NuvoraUploadCore.isFat32(null))
        assertEquals(fat32Max, NuvoraUploadCore.maxFileBytesFor("vfat"))
        assertEquals(
            NuvoraUploadCore.FAT16_MAX_FILE_BYTES,
            NuvoraUploadCore.maxFileBytesFor("fat16"),
        )
        assertEquals(Long.MAX_VALUE, NuvoraUploadCore.maxFileBytesFor("exfat"))
        assertEquals(Long.MAX_VALUE, NuvoraUploadCore.maxFileBytesFor(null))
        // O limite configurado continua valendo quando é menor que o do filesystem.
        assertEquals(1_000L, NuvoraUploadCore.maxFileBytesFor("exfat", 1_000L))
        assertEquals(1_000L, NuvoraUploadCore.maxFileBytesFor("vfat", 1_000L))
    }
}
