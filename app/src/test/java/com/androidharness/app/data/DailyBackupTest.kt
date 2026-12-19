package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DailyBackupTest {
    private val zone = ZoneId.of("America/Chicago")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): ZonedDateTime =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone)

    @Test fun `next run later today when time has not passed`() {
        val next = DailyBackupSchedule.nextRunMillis(2, 0, at(2026, 12, 19, 1, 30))
        assertEquals(at(2026, 12, 19, 2, 0).toInstant().toEpochMilli(), next)
    }

    @Test fun `next run tomorrow when time has passed or is exactly now`() {
        assertEquals(
            at(2026, 12, 20, 2, 0).toInstant().toEpochMilli(),
            DailyBackupSchedule.nextRunMillis(2, 0, at(2026, 12, 19, 3, 0)),
        )
        assertEquals(
            at(2026, 12, 20, 2, 0).toInstant().toEpochMilli(),
            DailyBackupSchedule.nextRunMillis(2, 0, at(2026, 12, 19, 2, 0)),
        )
    }

    @Test fun `next run keeps local time across spring forward`() {
        // 2026-03-08 clocks jump 02:00 to 03:00 in America/Chicago.
        val next = DailyBackupSchedule.nextRunMillis(2, 30, at(2026, 3, 7, 12, 0))
        val local = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(next), zone)
        assertEquals(8, local.dayOfMonth)
        // The nonexistent 02:30 resolves forward, never backward into the past.
        assertTrue(local.hour >= 2)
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
}
