package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OG notification pins, restored exactly from upstream
 * Sanuu7/AndroidHarness after the 91 to 95 channel, group,
 * priority, visibility, Samsung-extra, and diagnostic experiments
 * left the shade empty. The running notification is the upstream
 * builder, channel, and style again: agent_runs at
 * IMPORTANCE_LOW, id 9101, ongoing service card with Stop, and
 * promoted indeterminate ProgressStyle only while active on
 * Android 16+, plus extra subtext/big-text health, phase,
 * progress, and watchdog info with red accent. No group, no companion, no canPost gate, no
 * Samsung automation extra, no priority or visibility overrides.
 */
class RunningNotificationTest {

    private val source: String =
        File("src/main/java/com/androidharness/app/AgentService.kt")
            .readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }
            .joinToString("\n")

    private fun slice(from: String, until: String): String {
        val start = source.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        val end = source.indexOf(until, start)
        assertTrue("marker not found after $from: $until", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `OG channel and id restored exactly`() {
        assertEquals("agent_runs", AgentService.CHANNEL_ID)
        assertEquals(9101, AgentService.NOTIFICATION_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.RESULTS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ERRORS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ALERT_CHANNEL_ID)
        val channels = slice("private fun createChannels()", "private fun contentIntent")
        val running = channels.substring(
            channels.indexOf("CHANNEL_ID,"),
            channels.indexOf("RunResultNotifications.createChannels"),
        )
        assertTrue(running.contains("NotificationManager.IMPORTANCE_LOW"))
        assertFalse(running.contains("IMPORTANCE_HIGH"))
        assertFalse(channels.contains("deleteNotificationChannel"))
        assertFalse(source.contains("agent_runs_v"))
    }

    @Test
    fun `OG builder restored exactly with promoted progress while active`() {
        val build = slice("private fun buildNotification", "private fun appPendingIntent")
        assertTrue(build.contains("NotificationCompat.Builder(this, CHANNEL_ID)"))
        assertTrue(build.contains(".setContentTitle(\"AndroidHarness\")"))
        assertTrue(build.contains(".setOnlyAlertOnce(true)"))
        assertTrue(build.contains(".setOngoing(true)"))
        assertTrue(build.contains(".setAutoCancel(false)"))
        assertTrue(build.contains(".setCategory(NotificationCompat.CATEGORY_SERVICE)"))
        assertTrue(build.contains(".setShowWhen(false)"))
        assertTrue(build.contains("getString(R.string.settings_action_stop)"))
        assertTrue(build.contains("RuntimeNotifier.active.value"))
        assertTrue(build.contains("status != AgentRunStatus.Idle"))
        assertTrue(build.contains("Build.VERSION_CODES.BAKLAVA"))
        assertTrue(build.contains(".setRequestPromotedOngoing(true)"))
        assertTrue(build.contains(".setShortCriticalText(liveUpdateShortText(status))"))
        assertTrue(
            build.contains(
                ".setStyle(NotificationCompat.ProgressStyle()" +
                    ".setProgressIndeterminate(true))",
            ),
        )
        assertFalse(build.contains("setGroup("))
        assertFalse(build.contains("canPostPromotedNotifications"))
        assertFalse(build.contains("ongoingActivityNoti"))
        assertFalse(build.contains("setPriority("))
        assertFalse(build.contains("setVisibility("))
        assertFalse(build.contains("setForegroundServiceBehavior("))
        assertTrue(build.contains(".setSubText(extra)"))
        assertTrue(build.contains("BigTextStyle"))
        assertTrue(build.contains("notificationLine(System.currentTimeMillis())"))
        assertTrue(build.contains(".setColor(0xFFFF0000.toInt())"))
        assertFalse(source.contains("SHADE_NOTIFICATION_ID"))
        assertFalse(source.contains("shouldPostShadeCompanion"))
        assertFalse(source.contains("RUNNING_GROUP"))
    }

    @Test
    fun `channels exist before the service promotes itself to foreground`() {
        val onCreate = slice("override fun onCreate()", "private fun startForegroundWithType")
        val createAt = onCreate.indexOf("createChannels()")
        val promoteAt = onCreate.indexOf("startForegroundWithType(buildNotification")
        assertTrue("createChannels() missing from onCreate", createAt >= 0)
        assertTrue("startForeground promotion missing from onCreate", promoteAt >= 0)
        assertTrue("channels must be created before promotion", createAt < promoteAt)
    }

    @Test
    fun `keep alive toggle does not block foreground service start`() {
        val acquire = slice("fun acquireKeepalive", "fun releaseKeepalive")
        assertTrue(acquire.contains("runInBackground"))
        assertFalse(acquire.contains("canHoldWakeLock"))
    }

    @Test
    fun `shade heal decision is bounded and never targets user blocks`() {
        // Active, absent, allowed, LOW channel: heal.
        assertTrue(shouldHealShade(true, false, true, 2, 0, 0, 100_000))
        // Visible, inactive, app blocked, channel blocked/missing: no heal.
        assertFalse(shouldHealShade(true, true, true, 2, 0, 0, 100_000))
        assertFalse(shouldHealShade(false, false, true, 2, 0, 0, 100_000))
        assertFalse(shouldHealShade(true, false, false, 2, 0, 0, 100_000))
        assertFalse(shouldHealShade(true, false, true, 0, 0, 0, 100_000))
        assertFalse(shouldHealShade(true, false, true, null, 0, 0, 100_000))
        // Bounded attempts and spacing.
        assertFalse(shouldHealShade(true, false, true, 2, 3, 0, 100_000))
        assertFalse(shouldHealShade(true, false, true, 2, 1, 90_000, 100_000))
        assertTrue(shouldHealShade(true, false, true, 2, 1, 30_000, 100_000))
    }

    @Test
    fun `heal reposts same OG id and app never snoozes its own notification`() {
        assertTrue(source.contains("nm.cancel(NOTIFICATION_ID)"))
        assertTrue(source.contains("shouldHealShade("))
        assertFalse(source.contains("snoozeNotification"))
        assertFalse(source.contains(".snooze("))
        assertFalse(source.contains("deleteNotificationChannel"))
    }
}
