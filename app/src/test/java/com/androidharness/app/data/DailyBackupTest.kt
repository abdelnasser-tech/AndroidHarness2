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
}
