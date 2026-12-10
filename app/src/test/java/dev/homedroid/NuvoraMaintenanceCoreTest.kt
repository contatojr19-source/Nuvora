package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NuvoraMaintenanceCoreTest {
    private val now = 1_800_000_000_000L // instante fixo, para os limites não dependerem do relógio
    private val day = NuvoraMaintenanceCore.DAY_MS
    private val hour = NuvoraMaintenanceCore.HOUR_MS

    // Retenção da lixeira (30 dias).

    @Test fun trashOlderThanRetentionIsExpired() {
        assertTrue(NuvoraMaintenanceCore.retentionExpired(now - 31 * day, now))
    }

    @Test fun trashExactlyAtRetentionIsExpired() {
        assertTrue(NuvoraMaintenanceCore.retentionExpired(now - 30 * day, now))
    }

    @Test fun trashWithinRetentionIsNotExpired() {
        assertFalse(NuvoraMaintenanceCore.retentionExpired(now - 29 * day, now))
        assertFalse(NuvoraMaintenanceCore.retentionExpired(now, now))
    }

    @Test fun notTrashedNeverExpires() {
        assertFalse(NuvoraMaintenanceCore.retentionExpired(null, now))
    }

    @Test fun futureTrashTimestampDoesNotExpire() {
        assertFalse(NuvoraMaintenanceCore.retentionExpired(now + day, now))
    }

    @Test fun customRetentionDaysAreHonoured() {
        assertTrue(NuvoraMaintenanceCore.retentionExpired(now - 8 * day, now, retentionDays = 7))
        assertFalse(NuvoraMaintenanceCore.retentionExpired(now - 6 * day, now, retentionDays = 7))
    }

    // Expiração de uploads (24 h sem PATCH; sessão de 7 dias).

    @Test fun uploadIdleOver24hIsExpired() {
        assertTrue(NuvoraMaintenanceCore.uploadExpired(now - 25 * hour, now))
    }

    @Test fun uploadIdleExactly24hIsNotExpired() {
        // O limite é "mais de 24 h": exatamente 24 h ainda pode receber o próximo PATCH.
        assertFalse(NuvoraMaintenanceCore.uploadExpired(now - 24 * hour, now))
    }

    @Test fun uploadIdleWithin24hIsNotExpired() {
        assertFalse(NuvoraMaintenanceCore.uploadExpired(now - 23 * hour, now))
    }

    @Test fun uploadWithFutureTimestampDoesNotExpire() {
        assertFalse(NuvoraMaintenanceCore.uploadExpired(now + hour, now))
    }

    @Test fun uploadSessionOver7DaysIsExpired() {
        assertTrue(NuvoraMaintenanceCore.uploadSessionExpired(now - 8 * day, now))
    }

    @Test fun uploadSessionExactly7DaysIsNotExpired() {
        assertFalse(NuvoraMaintenanceCore.uploadSessionExpired(now - 7 * day, now))
    }

    @Test fun uploadSessionWithin7DaysIsNotExpired() {
        assertFalse(NuvoraMaintenanceCore.uploadSessionExpired(now - 6 * day, now))
    }

    // Alerta de disco (> 90% de uso).

    @Test fun diskAlertAboveNinetyPercent() {
        assertTrue(NuvoraMaintenanceCore.diskAlert(1000L, 90L))
        assertTrue(NuvoraMaintenanceCore.diskAlert(1000L, 0L))
    }

    @Test fun diskAlertAtExactlyNinetyPercentIsSilent() {
        assertFalse(NuvoraMaintenanceCore.diskAlert(1000L, 100L))
    }

    @Test fun diskAlertBelowNinetyPercentIsSilent() {
        assertFalse(NuvoraMaintenanceCore.diskAlert(1000L, 200L))
        assertFalse(NuvoraMaintenanceCore.diskAlert(240L * 1024L * 1024L * 1024L, 100L * 1024L * 1024L * 1024L))
    }

    @Test fun diskAlertWithUnknownTotalIsSilent() {
        assertFalse(NuvoraMaintenanceCore.diskAlert(0L, 0L))
        assertFalse(NuvoraMaintenanceCore.diskAlert(-1L, 0L))
    }

    @Test fun diskUsagePercentIsClamped() {
        assertEquals(95.0, NuvoraMaintenanceCore.diskUsagePercent(1000L, 50L), 0.001)
        assertEquals(0.0, NuvoraMaintenanceCore.diskUsagePercent(1000L, 1000L), 0.001)
        assertEquals(100.0, NuvoraMaintenanceCore.diskUsagePercent(1000L, -10L), 0.001)
        assertEquals(0.0, NuvoraMaintenanceCore.diskUsagePercent(1000L, 2000L), 0.001)
        assertEquals(0.0, NuvoraMaintenanceCore.diskUsagePercent(0L, 0L), 0.001)
    }

    // Intervalo de backup do banco (24 h).

    @Test fun backupDueWhenNeverBackedUp() {
        assertTrue(NuvoraMaintenanceCore.nextBackupDue(null, now))
    }

    @Test fun backupDueAfterInterval() {
        assertTrue(NuvoraMaintenanceCore.nextBackupDue(now - 25 * hour, now))
        assertTrue(NuvoraMaintenanceCore.nextBackupDue(now - 24 * hour, now))
    }

    @Test fun backupNotDueWithinInterval() {
        assertFalse(NuvoraMaintenanceCore.nextBackupDue(now - 23 * hour, now))
    }

    @Test fun backupWithFutureTimestampIsNotDue() {
        assertFalse(NuvoraMaintenanceCore.nextBackupDue(now + hour, now))
    }

    // Uso por usuário e quota.

    @Test fun usageByUserSumsPerUser() {
        val usage = NuvoraMaintenanceCore.usageByUser(
            listOf(
                NuvoraMaintenanceCore.UserUsage("alice", 100L),
                NuvoraMaintenanceCore.UserUsage("bob", 50L),
                NuvoraMaintenanceCore.UserUsage("alice", 25L),
            ),
        )
        assertEquals(mapOf("alice" to 125L, "bob" to 50L), usage)
    }

    @Test fun usageByUserIgnoresBlankUsersAndNegativeBytes() {
        val usage = NuvoraMaintenanceCore.usageByUser(
            listOf(
                NuvoraMaintenanceCore.UserUsage("", 100L),
                NuvoraMaintenanceCore.UserUsage("  ", 100L),
                NuvoraMaintenanceCore.UserUsage("alice", -5L),
                NuvoraMaintenanceCore.UserUsage("alice", 10L),
            ),
        )
        assertEquals(mapOf("alice" to 10L), usage)
    }

    @Test fun usageByUserOfEmptyListIsEmpty() {
        assertTrue(NuvoraMaintenanceCore.usageByUser(emptyList()).isEmpty())
    }

    @Test fun quotaExceededOnlyAboveQuota() {
        assertFalse(NuvoraMaintenanceCore.quotaExceeded(100L, 100L))
        assertTrue(NuvoraMaintenanceCore.quotaExceeded(101L, 100L))
    }

    @Test fun zeroQuotaMeansUnlimited() {
        assertFalse(NuvoraMaintenanceCore.quotaExceeded(Long.MAX_VALUE, 0L))
    }
}
