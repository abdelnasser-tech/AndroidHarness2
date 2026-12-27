package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyBackupTest {
    private val zone = ZoneId.of("America/Chicago")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): ZonedDateTime =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)

    @Test fun `next run is next local midnight`() {
        assertEquals(
            at(2026, 12, 20, 0, 0).toInstant().toEpochMilli(),
            DailyBackupSchedule.nextMidnightMillis(at(2026, 12, 19, 15, 30)),
        )
        // Exactly midnight rolls to the following midnight, never runs twice.
        assertEquals(
            at(2026, 12, 21, 0, 0).toInstant().toEpochMilli(),
            DailyBackupSchedule.nextMidnightMillis(at(2026, 12, 20, 0, 0)),
        )
        assertEquals(0, DailyBackupSettings().hour)
        assertEquals(0, DailyBackupSettings().minute)
    }

    @Test fun `next midnight keeps local time across DST`() {
        // Spring forward 2026-03-08 and fall back 2026-11-01 in America/Chicago:
        // the next run is local 00:00, 23 or 25 elapsed hours later, not fixed 24.
        val spring = ZonedDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(DailyBackupSchedule.nextMidnightMillis(at(2026, 3, 8, 12, 0))), zone)
        assertEquals(at(2026, 3, 9, 0, 0), spring)
        val fall = ZonedDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(DailyBackupSchedule.nextMidnightMillis(at(2026, 11, 1, 12, 0))), zone)
        assertEquals(at(2026, 11, 2, 0, 0), fall)
    }

    @Test fun `next midnight follows the current timezone`() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val nowTokyo = at(2026, 12, 19, 15, 30).withZoneSameInstant(tokyo)
        val next = ZonedDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(DailyBackupSchedule.nextMidnightMillis(nowTokyo)), tokyo)
        assertEquals(0, next.hour)
        assertEquals(0, next.minute)
        assertTrue(next.toLocalDate().isAfter(nowTokyo.toLocalDate()))
    }

    @Test fun `prune keeps newest N own backups only`() {
        val names = listOf(
            "androidharness2-auto-20261219-020000.harnessbackup",
            "androidharness2-auto-20261218-020000.harnessbackup",
            "androidharness2-auto-20261217-020000.harnessbackup",
            "androidharness2-auto-20261216-020000-2.harnessbackup",
            "androidharness-backup-2026-12-19.harnessbackup",
            "notes.txt",
            "androidharness2-auto-bad.harnessbackup",
        )
        assertEquals(
            listOf(
                "androidharness2-auto-20261217-020000.harnessbackup",
                "androidharness2-auto-20261216-020000-2.harnessbackup",
            ),
            DailyBackupRetention.selectPrune(names, keep = 2),
        )
    }

    @Test fun `prune with keep above count deletes nothing and keep is at least one`() {
        val names = listOf("androidharness2-auto-20261219-020000.harnessbackup")
        assertEquals(emptyList<String>(), DailyBackupRetention.selectPrune(names, keep = 7))
        assertEquals(
            listOf("androidharness2-auto-20261218-020000.harnessbackup"),
            DailyBackupRetention.selectPrune(
                names + "androidharness2-auto-20261218-020000.harnessbackup", keep = 0,
            ),
        )
    }

    @Test fun `file name matches retention pattern`() {
        val name = DailyBackupRetention.fileName(at(2026, 12, 19, 2, 0).toInstant().toEpochMilli(), zone)
        assertEquals("androidharness2-auto-20261219-020000.harnessbackup", name)
        assertTrue(DailyBackupRetention.NAME_PATTERN.matches(name))
    }

    @Test fun `encryption is off by default and encrypted names prune with plaintext ones`() {
        assertEquals(false, DailyBackupSettings().encrypt)
        val atMillis = at(2026, 12, 19, 2, 0).toInstant().toEpochMilli()
        val enc = DailyBackupRetention.fileName(atMillis, zone, encrypted = true)
        assertEquals("androidharness2-auto-20261219-020000.harnessbackup.enc", enc)
        assertTrue(DailyBackupRetention.NAME_PATTERN.matches(enc))
        assertTrue(DailyBackupRetention.NAME_PATTERN.matches(
            "androidharness2-auto-20261219-020000-2.harnessbackup.enc"))
        val names = listOf(
            enc,
            "androidharness2-auto-20261218-020000.harnessbackup",
            "androidharness2-auto-20261217-020000.harnessbackup.enc",
            "androidharness2-auto-20261216-020000.harnessbackup.enc.bak",
        )
        assertEquals(
            listOf("androidharness2-auto-20261217-020000.harnessbackup.enc"),
            DailyBackupRetention.selectPrune(names, keep = 2),
        )
    }

    @Test fun `backup notifications default on`() {
        assertTrue(DailyBackupSettings().notify)
    }

    @Test fun `manual backup notification includes destination size and time`() {
        val at = at(2026, 12, 20, 14, 54).toInstant().toEpochMilli()
        val content = BackupNotificationContentBuilder.build(
            BackupNotificationKind.MANUAL,
            success = true,
            destinationName = "Download/AndroidHarness2/backups/androidharness2-auto-20261220-145400.harnessbackup",
            sizeBytes = 12_582_912,
            atMillis = at,
            zone = zone,
        )
        assertEquals("Manual backup complete", content.title)
        assertTrue(content.text.contains("Download/AndroidHarness2/backups/"))
        assertTrue(content.text.contains("12.0 MB"))
        assertTrue(content.text.contains("2:54 PM"))
        assertTrue(content.bigText.contains("Destination:"))
        assertTrue(content.bigText.contains("Size: 12.0 MB"))
    }

    @Test fun `destination selection by sdk and folder`() {
        assertEquals(DailyBackupDestination.MEDIASTORE_DOWNLOADS,
            DailyBackupDestinationPolicy.select(36, null))
        assertEquals(DailyBackupDestination.MEDIASTORE_DOWNLOADS,
            DailyBackupDestinationPolicy.select(29, ""))
        assertEquals(DailyBackupDestination.APP_SPECIFIC,
            DailyBackupDestinationPolicy.select(28, null))
        assertEquals(DailyBackupDestination.SAF_FOLDER,
            DailyBackupDestinationPolicy.select(36, "content://tree/x"))
        assertEquals("Download/AndroidHarness2/backups",
            DailyBackupDestinationPolicy.label(DailyBackupDestination.MEDIASTORE_DOWNLOADS))
    }

    @Test fun `eacces at destination is plain repair not retry`() {
        val error = java.io.FileNotFoundException(
            "/storage/emulated/0/Download/AndroidHarness2/backups/x: open failed: EACCES (Permission denied)")
        val info = DailyBackupFailure.classify(error, DailyBackupPhase.DESTINATION)
        assertTrue(info.repairNeeded)
        assertFalse(info.retryable)
        assertTrue(info.plainMessage.contains("denied access"))
        assertFalse(info.plainMessage.contains("/storage"))
        val stale = DailyBackupFailure.classify(
            SecurityException("grant revoked"), DailyBackupPhase.DESTINATION)
        assertTrue(stale.repairNeeded)
        val space = DailyBackupFailure.classify(
            java.io.IOException("ENOSPC No space left"), DailyBackupPhase.STAGE)
        assertFalse(space.retryable)
        assertTrue(space.plainMessage.contains("free storage"))
    }

    @Test fun `unique name and duplicate prune entries`() {
        val base = "androidharness2-auto-20261223-000100.harnessbackup"
        assertEquals(base, DailyBackupRetention.uniqueName(base, emptySet()))
        assertEquals("androidharness2-auto-20261223-000100-2.harnessbackup",
            DailyBackupRetention.uniqueName(base, setOf(base)))
        assertEquals("androidharness2-auto-20261223-000100-3.harnessbackup.enc",
            DailyBackupRetention.uniqueName("$base.enc", setOf("$base.enc",
                "androidharness2-auto-20261223-000100-2.harnessbackup.enc")))
        val entries = listOf(
            DailyBackupRetention.Entry(base, "1", 100),
            DailyBackupRetention.Entry(base, "2", 200),
            DailyBackupRetention.Entry("androidharness2-auto-20261222-000100.harnessbackup", "3", 50),
            DailyBackupRetention.Entry("notes.txt", "4", 999),
        )
        val prune = DailyBackupRetention.selectPruneEntries(entries, keep = 1)
        assertEquals(listOf("1", "3"), prune.map { it.id })
    }

    @Test fun `failure notification names last success and repair`() {
        val at = at(2026, 12, 23, 0, 1).toInstant().toEpochMilli()
        val last = at(2026, 12, 22, 0, 1).toInstant().toEpochMilli()
        val content = BackupNotificationContentBuilder.build(
            BackupNotificationKind.DAILY, success = false,
            destinationName = "Download/AndroidHarness2/backups", sizeBytes = null,
            atMillis = at, error = "Android denied access to the backup destination.",
            lastSuccessAt = last, repairNeeded = true, zone = zone,
        )
        assertTrue(content.bigText.contains("Last successful backup: Dec 22"))
        assertTrue(content.bigText.contains("Repair destination"))
        assertTrue(content.bigText.contains("Retry now"))
    }

    @Test fun `diagnostics redact folder uri and status secrets`() {
        val settings = DailyBackupSettings(
            enabled = true, folderUri = "content://secret/tree",
            lastStatus = "failed token=abc123 at /storage/emulated/0/private",
            repairNeeded = true, safetyCopyName = "x.harnessbackup",
        )
        val text = DailyBackupDiagnostics.build(settings, 36, 123)
        assertFalse(text.contains("content://"))
        assertFalse(text.contains("abc123"))
        assertFalse(text.contains("/storage"))
        assertTrue(text.contains("Repair needed: true"))
        assertTrue(text.contains("SAF_FOLDER"))
    }

    @Test fun `stale eacces migration marks repair retry due plain status`() {
        val stale = DailyBackupSettings(
            enabled = true, keep = 7, notify = true,
            lastSuccessAt = 1797919296626, lastFailureAt = 1798006500903,
            lastStatus = "EACCES", repairNeeded = false,
        )
        val migrated = DailyBackupMigration.migrate(
            stale, now = 1798007000000,
            destinationLabel = "Download/AndroidHarness2/backups")
        assertTrue(migrated.repairNeeded)
        assertTrue(migrated.retryDue)
        assertEquals("destination", migrated.lastFailurePhase)
        assertEquals("EACCES", migrated.lastErrorClass)
        assertTrue(migrated.lastStatus!!.contains("denied access"))
        assertTrue(migrated.lastStatus!!.contains("due now"))
        assertFalse(migrated.lastStatus!!.contains("Dec 24"))
        val diagnostics = DailyBackupDiagnostics.build(migrated, 36, 1798007000000)
        assertTrue(diagnostics.contains("Retry due now: true"))
        assertTrue(diagnostics.contains("Last file: unknown"))
        assertTrue(diagnostics.contains("Last sha256: unknown"))
        assertTrue(diagnostics.contains("Last Backup now tap at:"))
        assertTrue(diagnostics.contains("Enqueue state:"))
    }

    @Test fun `g9 upgrade drops previous build error banner but keeps retry and history`() {
        // T11: old daily-backup EACCES banner stored, then upgrade.
        val now = 1798007000000
        val legacy = DailyBackupSettings(
            enabled = true, lastSuccessAt = now - 86400000, lastFailureAt = now - 3600000,
            lastStatus = "EACCES", repairNeeded = true, retryDue = true,
            runState = "failed", runPhase = "destination",
            lastErrorClass = "EACCES", lastFailurePhase = "destination",
            safetyCopyName = "safety.harnessbackup", bannerVersionCode = 0,
        )
        val migrated = DailyBackupMigration.migrate(
            legacy, now, processRestarted = true, currentVersionCode = 119)
        assertEquals(null, migrated.lastStatus)
        assertFalse(migrated.repairNeeded)
        assertEquals("idle", migrated.runState)
        assertEquals(null, migrated.lastErrorClass)
        assertEquals(119, migrated.bannerVersionCode)
        // Work and history survive the banner drop.
        assertTrue(migrated.retryDue)
        assertEquals(now - 3600000, migrated.lastFailureAt)
        assertEquals("safety.harnessbackup", migrated.safetyCopyName)
        // Next foreground migration must not resurrect the banner from
        // the kept failure timestamp.
        val again = DailyBackupMigration.migrate(migrated, now + 60000, currentVersionCode = 119)
        assertEquals(null, again.lastStatus)
        assertFalse(again.repairNeeded)
        assertTrue(again.retryDue)
    }

    @Test fun `g9 same build restart keeps banner and downgrade drops it`() {
        val now = 1798007000000
        val current = DailyBackupSettings(
            enabled = true, lastSuccessAt = now - 86400000, lastFailureAt = now - 3600000,
            lastStatus = "Backup failed: denied. Repair or retry is due now.",
            repairNeeded = true, retryDue = true, runState = "failed",
            bannerVersionCode = 119,
        )
        val restarted = DailyBackupMigration.migrate(
            current, now, processRestarted = true, currentVersionCode = 119)
        assertTrue(restarted.repairNeeded)
        assertTrue(restarted.lastStatus!!.contains("denied"))
        val downgraded = DailyBackupMigration.migrate(
            current, now, processRestarted = true, currentVersionCode = 118)
        assertEquals(null, downgraded.lastStatus)
        assertFalse(downgraded.repairNeeded)
        assertEquals(118, downgraded.bannerVersionCode)
        assertTrue(downgraded.retryDue)
    }

    @Test fun `g9 success status is not an error banner and survives upgrade`() {
        val now = 1798007000000
        val success = DailyBackupSettings(
            enabled = true, lastSuccessAt = now - 3600000, lastFailureAt = now - 86400000,
            lastStatus = "Backup complete.", runState = "success", bannerVersionCode = 118,
        )
        val migrated = DailyBackupMigration.migrate(
            success, now, processRestarted = true, currentVersionCode = 119)
        assertEquals("Backup complete.", migrated.lastStatus)
        assertEquals("success", migrated.runState)
    }

    @Test fun `stuck in flight expires and restart recovers`() {
        val now = 1798007000000
        val stuck = DailyBackupSettings(
            runState = "running", runPhase = "building archive",
            runStartedAt = now - DailyBackupMigration.STUCK_AFTER_MS - 1,
        )
        assertTrue(DailyBackupMigration.isStuck(stuck, now))
        val migrated = DailyBackupMigration.migrate(stuck, now)
        assertEquals("interrupted", migrated.runState)
        assertTrue(migrated.retryDue)
        val fresh = stuck.copy(runStartedAt = now - 1000)
        assertFalse(DailyBackupMigration.isStuck(fresh, now))
        val restarted = DailyBackupMigration.migrate(fresh, now, processRestarted = true)
        assertEquals("interrupted", restarted.runState)
    }

    @Test fun `metadata backfill only when provable`() {
        val success = at(2026, 12, 22, 0, 1).toInstant().toEpochMilli() + 36000
        val settings = DailyBackupSettings(lastSuccessAt = success)
        val entry = DailyBackupMigration.ListingEntry(
            "androidharness2-auto-20261222-000100.harnessbackup", 12345, success - 36000, "1")
        assertEquals(entry, DailyBackupMigration.backfillCandidate(settings, listOf(entry)))
        assertEquals(null, DailyBackupMigration.backfillCandidate(settings, emptyList()))
        assertEquals(null, DailyBackupMigration.backfillCandidate(
            settings, listOf(entry.copy(modifiedAt = success - 86400000))))
        assertEquals(null, DailyBackupMigration.backfillCandidate(
            settings.copy(lastFileName = "already.harnessbackup"), listOf(entry)))
    }

    @Test fun `success clears stale failure only after verified publish`() {
        val stale = DailyBackupSettings(
            lastSuccessAt = 100, lastFailureAt = 200, repairNeeded = true,
            retryDue = true, runState = "running", lastErrorClass = "EACCES",
        )
        val unverified = DailyBackupMigration.clearAfterVerifiedSuccess(stale, verified = false)
        assertEquals(200, unverified.lastFailureAt)
        assertTrue(unverified.repairNeeded)
        val verified = DailyBackupMigration.clearAfterVerifiedSuccess(stale, verified = true)
        assertEquals(0, verified.lastFailureAt)
        assertFalse(verified.repairNeeded)
        assertFalse(verified.retryDue)
        assertEquals("success", verified.runState)
    }

    @Test fun `daily backup failure notification sanitizes secrets and paths`() {
        val at = at(2026, 12, 20, 2, 0).toInstant().toEpochMilli()
        val content = BackupNotificationContentBuilder.build(
            BackupNotificationKind.DAILY,
            success = false,
            destinationName = "Chosen backup folder",
            sizeBytes = null,
            atMillis = at,
            error = "Failed password=hunter2 token=abc123 at content://com.example/tree/secret /storage/emulated/0/Download/private",
            zone = zone,
        )
        assertEquals("Daily backup failed", content.title)
        assertTrue(content.bigText.contains("Chosen backup folder"))
        assertTrue(content.bigText.contains("2:00 AM"))
        assertFalse(content.bigText.contains("hunter2"))
        assertFalse(content.bigText.contains("abc123"))
        assertFalse(content.bigText.contains("content://"))
        assertFalse(content.bigText.contains("/storage/emulated"))
    }

    @Test fun `over cap failure names actual size and 100 MB limit without repair or retry`() {
        val error = BackupArchiveCap.ExceededException(BackupArchiveCap.MAX_BYTES + 123)
        val info = DailyBackupFailure.classify(error, DailyBackupPhase.STAGE)
        assertFalse(info.repairNeeded)
        assertFalse(info.retryable)
        assertTrue(info.plainMessage.contains("${BackupArchiveCap.MAX_BYTES + 123} bytes"))
        assertTrue(info.plainMessage.contains("100 MB"))
        assertTrue(info.plainMessage.contains("Partial backup deleted"))
    }
}
