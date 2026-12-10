package dev.nuvora.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCoreTest {

    private fun record(id: String, dateAddedMs: Long, sizeBytes: Long = 1024L) =
        BackupCore.MediaRecord(id = id, name = "foto.jpg", sizeBytes = sizeBytes, dateAddedMs = dateAddedMs, mime = "image/jpeg")

    @Test fun candidateIsNewerAndNotUploaded() {
        assertTrue(BackupCore.isCandidate(record("m1", 2000L), lastBackupMs = 1000L, uploadedIds = emptySet()))
    }

    @Test fun notCandidateWhenOlderThanWatermark() {
        assertFalse(BackupCore.isCandidate(record("m1", 500L), lastBackupMs = 1000L, uploadedIds = emptySet()))
    }

    @Test fun notCandidateWhenEqualToWatermark() {
        assertFalse(BackupCore.isCandidate(record("m1", 1000L), lastBackupMs = 1000L, uploadedIds = emptySet()))
    }

    @Test fun notCandidateWhenAlreadyUploaded() {
        assertFalse(BackupCore.isCandidate(record("m1", 2000L), lastBackupMs = 1000L, uploadedIds = setOf("m1")))
        assertFalse(BackupCore.isCandidate(record("m1", 2000L), lastBackupMs = 1000L, uploadedIds = setOf("m1", "m2")))
    }

    @Test fun quotaUnlimitedAllowsAnything() {
        assertTrue(BackupCore.quotaAllows(usedBytes = 999_999_999L, quotaBytes = 0L, fileSize = 10L * 1024L * 1024L))
    }

    @Test fun quotaAllowsWhenItFits() {
        assertTrue(BackupCore.quotaAllows(usedBytes = 1000L, quotaBytes = 2000L, fileSize = 1000L))
        assertTrue(BackupCore.quotaAllows(usedBytes = 0L, quotaBytes = 1000L, fileSize = 0L))
    }

    @Test fun quotaDeniesWhenItExceeds() {
        assertFalse(BackupCore.quotaAllows(usedBytes = 1500L, quotaBytes = 2000L, fileSize = 501L))
        assertFalse(BackupCore.quotaAllows(usedBytes = 2000L, quotaBytes = 2000L, fileSize = 1L))
        assertFalse(BackupCore.quotaAllows(usedBytes = 3000L, quotaBytes = 2000L, fileSize = 0L))
    }
}
