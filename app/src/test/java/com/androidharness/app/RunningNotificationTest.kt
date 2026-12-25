package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pins for the running (foreground-service) notification.
 *
 * Pre-4.1-91 the notification posted on channel `agent_runs` at
 * IMPORTANCE_LOW with no explicit priority and the platform-default
 * foreground-service behavior. On Samsung/One UI that combination is
 * minimized into the silent section of the shade (or deferred), so a
 * running agent looked like it had no notification at all.
 *
 * The fix has three load-bearing parts, and each one is easy to undo
 * by accident in a cleanup:
 *
 * 1. A NEW channel id (`agent_runs_v4`) at IMPORTANCE_HIGH.
 *    Channel importance is immutable once the channel exists on a
 *    device: editing IMPORTANCE_LOW to IMPORTANCE_HIGH on the old
 *    id is a no-op on every existing install, which is exactly the
 *    population that hit the bug. The id bump is the fix, not a
 *    rename for tidiness.
 * 2. PRIORITY_HIGH + FOREGROUND_SERVICE_IMMEDIATE on the builder,
 *    so pre-O ranking and the Android 12+ FGS-notification deferral
 *    (up to 10 s) cannot bury or delay it either.
 * 3. setOnlyAlertOnce(true) stays paired with the higher importance,
 *    so status updates re-posting this notification do not buzz on
 *    every tool call. Raising importance without it trades a hidden
 *    notification for a noisy one.
 *
 * There is no Robolectric in this module, so builder/channel wiring
 * is pinned at source level (comment lines stripped, pins scoped to
 * the owning function so a mention elsewhere cannot satisfy them),
 * and the runtime values are asserted on device by
 * RunningNotificationDeviceTest.
 */
class RunningNotificationTest {

    // Strip comment lines before pinning: a comment mentioning a
    // required call must not satisfy a pin whose code was deleted,
    // and a comment mentioning a forbidden one is not the thing.
    private val source: String =
        File("src/main/java/com/androidharness/app/AgentService.kt")
            .readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("//") || line.startsWith("*")
            }
            .joinToString("\n")

    /** Code between two markers, so pins cannot be satisfied by other functions. */
    private fun slice(from: String, until: String): String {
        val start = source.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        val end = source.indexOf(until, start)
        assertTrue("marker not found after $from: $until", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `running channel is the v2 id, not the immutable low-importance legacy id`() {
        assertEquals("agent_runs_v4", AgentService.CHANNEL_ID)
        assertNotEquals("agent_runs", AgentService.CHANNEL_ID)
        // The running channel must not collapse into a sibling channel:
        // results/errors/alerts have different importance and user
        // toggles, and sharing an id would couple those settings.
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.RESULTS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ERRORS_CHANNEL_ID)
        assertNotEquals(AgentService.CHANNEL_ID, AgentService.ALERT_CHANNEL_ID)
    }

    @Test
    fun `running channel is created at default importance with no badge`() {
        val channels = slice("private fun createChannels()", "private fun contentIntent")
        // Scope to the running channel's own constructor call: the
        // alert channel in the same function is IMPORTANCE_HIGH and
        // must not be able to satisfy this pin.
        val running = channels.substring(
            channels.indexOf("CHANNEL_ID,"),
            channels.indexOf("RunResultNotifications.createChannels"),
        )
        assertTrue(running.contains("NotificationManager.IMPORTANCE_HIGH"))
        assertFalse(running.contains("IMPORTANCE_LOW"))
        assertFalse(running.contains("IMPORTANCE_MIN"))
        assertFalse(running.contains("IMPORTANCE_NONE"))
        // An always-on service notice must not badge the launcher.
        assertTrue(running.contains("setShowBadge(false)"))
    }

    @Test
    fun `running notification is immediate, default priority, and alerts only once`() {
        val build = slice("private fun buildNotification", "private fun appPendingIntent")
        assertTrue(build.contains("NotificationCompat.Builder(this, CHANNEL_ID)"))
        assertTrue(build.contains(".setPriority(NotificationCompat.PRIORITY_HIGH)"))
        assertTrue(
            build.contains(
                ".setForegroundServiceBehavior(" +
                    "NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)",
            ),
        )
        assertFalse(build.contains("FOREGROUND_SERVICE_DEFERRED"))
        assertFalse(build.contains("PRIORITY_LOW"))
        assertFalse(build.contains("PRIORITY_MIN"))
        // The pairing that makes DEFAULT importance safe: re-posts on
        // every status change must not re-alert.
        assertTrue(build.contains(".setOnlyAlertOnce(true)"))
        // It is the persistent service notice, not a dismissible alert.
        assertTrue(build.contains(".setOngoing(true)"))
        assertTrue(build.contains(".setAutoCancel(false)"))
        assertTrue(build.contains(".setCategory(NotificationCompat.CATEGORY_SERVICE)"))
    }

    @Test
    fun `channels exist before the service promotes itself to foreground`() {
        // startForeground with a notification on a not-yet-created
        // channel posts on a fallback channel with platform-chosen
        // importance, silently reintroducing the buried-notification
        // bug on first run after install/upgrade.
        val onCreate = slice("override fun onCreate()", "private fun startForegroundWithType")
        val createAt = onCreate.indexOf("createChannels()")
        val promoteAt = onCreate.indexOf("refreshForegroundNotification(")
        assertTrue("createChannels() missing from onCreate", createAt >= 0)
        assertTrue("startForeground promotion missing from onCreate", promoteAt >= 0)
        assertTrue("channels must be created before promotion", createAt < promoteAt)
    }
    @Test
    fun `keep alive toggle does not block foreground service start`() {
        val acquire = slice("fun acquireKeepalive", "fun releaseKeepalive")
        assertTrue(acquire.contains("runInBackground"))
        assertFalse(acquire.contains("canHoldWakeLock"))
        val build = slice("private fun buildNotification", "private fun appPendingIntent")
        assertTrue(build.contains("android.ongoingActivityNoti.automation"))
        assertFalse(build.contains("android.ongoingActivityNoti.style"))
        assertTrue(build.contains("canPostPromotedNotifications"))
        assertFalse(build.contains("setGroup("))
        assertFalse(source.contains("RUNNING_GROUP"))
        // Idle: plain ongoing shade card, never promoted.
        assertTrue(build.contains("status != AgentRunStatus.Idle"))
        assertTrue(build.contains("RuntimeNotifier.active.value"))
        // Diagnostic names posted/importance/group/promoted state,
        // logged after posting so posted is real, not pre-post stale.
        assertTrue(build.contains("posted="))
        assertTrue(build.contains("shadePosted="))
        assertTrue(build.contains("channel="))
        assertTrue(build.contains("channelImportance="))
        assertTrue(build.contains("group="))
        assertTrue(build.contains("nowBarGate"))
        assertTrue(build.contains("hasPromotableCharacteristics"))
        val refresh = slice(
            "private fun refreshForegroundNotification",
            "private fun syncShadeCompanion",
        )
        assertTrue(
            refresh.indexOf("startForegroundWithType(notification)") <
                refresh.indexOf("logNotificationState(notification, status)"),
        )
    }

    @Test
    fun `snoozed legacy id rotated and promoted run keeps plain shade companion`() {
        // Device evidence Dec 24: key 9101 snoozed until
        // 2027-01-23, categories all on, shade empty active+idle.
        assertEquals(9111, AgentService.NOTIFICATION_ID)
        assertEquals(9101, AgentService.LEGACY_NOTIFICATION_ID)
        assertEquals(9112, AgentService.SHADE_NOTIFICATION_ID)
        assertNotEquals(AgentService.NOTIFICATION_ID, AgentService.SHADE_NOTIFICATION_ID)
        assertTrue(AgentService.shouldPostShadeCompanion(promoted = true))
        assertFalse(AgentService.shouldPostShadeCompanion(promoted = false))
        val sync = slice("private fun syncShadeCompanion", "private fun buildShadeCompanion")
        assertTrue(sync.contains("nm.cancel(LEGACY_NOTIFICATION_ID)"))
        assertTrue(sync.contains("nm.notify(SHADE_NOTIFICATION_ID, buildShadeCompanion(status))"))
        assertTrue(sync.contains("nm.cancel(SHADE_NOTIFICATION_ID)"))
        val companion = slice("private fun buildShadeCompanion", "private fun logNotificationState")
        assertTrue(companion.contains(".setOngoing(true)"))
        assertTrue(companion.contains(".setPriority(NotificationCompat.PRIORITY_HIGH)"))
        assertFalse(companion.contains("setGroup("))
        assertFalse(companion.contains("setRequestPromotedOngoing"))
        assertFalse(companion.contains("ProgressStyle"))
        assertFalse(companion.contains("ongoingActivityNoti"))
    }
}
