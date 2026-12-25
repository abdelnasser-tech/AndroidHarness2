package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class RunActivityTest {
    private fun requestActivity(now: Long = 1_000L): RunActivity =
        RunActivity(turnStartedAt = now, recentTokensPerSecond = 434.0)
            .request(now, RunRequestInfo(
                requestClass = "main", model = "muse-ember-1.1", wire = "chat",
                endpointHost = "https://api.meta.ai/v1?token=secret",
                attempt = 1, cacheIdentity = "system=same;history=append(+5);routingKey=same",
                firstTokenThresholdMs = 180_000, streamGapThresholdMs = 75_000, keySlot = 0,
            ))

    @Test fun verdictsUseLastProgressNotElapsedAlone() {
        val activity = requestActivity()
        assertEquals(RunVerdict.HEALTHY, activity.verdict(2_000))
        assertEquals(RunVerdict.SLOW, activity.verdict(25_000))
        assertEquals(RunVerdict.POSSIBLY_STUCK, activity.verdict(65_000))
        assertEquals(RunVerdict.STALLED, activity.verdict(181_000))
        val retrying = activity.retrying(65_000, 1, 2_000, "stall",
            StallRetryInfo("first-token", 64_000, 1, "prefix=same", 0, 0, 0))
        assertEquals(RunVerdict.RECOVERING, retrying.verdict(65_500))
        assertEquals(RunVerdict.FAILED, activity.failed(66_000, "DNS failed", NetworkFailureKind.DNS).verdict(66_000))
    }

    @Test fun writingHeartbeatShowsAgeOutputRateRecentAndQueue() {
        val activity = requestActivity()
            .stream(2_000, "text delta", outputChars = 400, thinkingChars = 0)
            .queue(2_100, 1)
        val line = activity.compactLine(12_000)
        assertTrue(line, line.contains("Writing response"))
        assertTrue(line, line.contains("last progress 10s ago"))
        assertTrue(line, line.contains("400 chars"))
        assertTrue(line, line.contains("recent 434 tk/s"))
        assertTrue(line, line.contains("queued 1 waiting on model"))
    }

    @Test fun notificationLineShowsHealthyPhaseProgressWatchdog() {
        val activity = requestActivity()
            .stream(2_000, "text delta", outputChars = 400, thinkingChars = 0)
        val line = activity.notificationLine(12_000)
        assertTrue(line, line.contains("Healthy"))
        assertTrue(line, line.contains("Writing response"))
        assertTrue(line, line.contains("phase "))
        assertTrue(line, line.contains("progress 10s ago"))
        assertTrue(line, line.contains("400 chars"))
        assertTrue(line, line.contains("watchdog "))
        assertTrue(line, line.contains(" left"))
    }

    @Test fun timelineCapsAtTwentyAndCopyRedacts() {
        var activity = requestActivity()
            .toolStarted(2_000, ToolCallData("1", "shell", """{"command":"cat /secret/path token=abc"}"""),
                "Running shell cat /secret/path", RunActivity.toolMetadata(
                    ToolCallData("1", "shell", """{"command":"iptables -A OUTPUT -j DROP"}"""), 2_000))
        repeat(30) { activity = activity.progress(3_000L + it, "event $it") }
        assertEquals(20, activity.timeline.size)
        val copy = activity.copyText(40_000)
        assertTrue(copy.contains("Endpoint host: api.meta.ai"))
        assertTrue(copy.contains("Network rollback:"))
        assertFalse(copy.contains("token=abc"))
        assertFalse(copy.contains("/secret/path"))
        assertFalse(copy.contains("https://"))
    }

    @Test fun networkClassificationDistinguishesDnsTcpTlsHttpAndBlock() {
        assertEquals(NetworkFailureKind.DNS,
            RunActivity.classifyNetworkFailure(UnknownHostException("x"), null))
        assertEquals(NetworkFailureKind.TCP_CONNECT,
            RunActivity.classifyNetworkFailure(ConnectException("refused"), null))
        assertEquals(NetworkFailureKind.TLS,
            RunActivity.classifyNetworkFailure(SSLException("handshake"), null))
        assertEquals(NetworkFailureKind.HTTP,
            RunActivity.classifyNetworkFailure(null, "HTTP 404", 404))
        assertEquals(NetworkFailureKind.SITE_DOWN_POSSIBLE,
            RunActivity.classifyNetworkFailure(null, "HTTP 503", 503))
        assertEquals(NetworkFailureKind.INTENTIONAL_BLOCK,
            RunActivity.classifyNetworkFailure(null, "domain blocked by guard"))
    }

    @Test fun toolLoopDiagnosticsShowCountStateAndClass() {
        val activity = requestActivity()
            .toolLoopState(2_000, "read_file", 2, "armed: next identical deterministic failure blocked", "image_text_read")
        assertTrue(activity.compactLine(2_100).contains("repeated tool failures 2"))
        val copy = activity.copyText(2_100)
        assertTrue(copy.contains("Loop breaker: armed"))
        assertTrue(copy.contains("Last tool error class: image_text_read"))
    }

    @Test fun loopBreakerBlockShowsCallCountFixAndUserChoices() {
        val activity = requestActivity().toolLoopState(
            2_000, "file_info", 2, "blocked third identical deterministic failure",
            "not_found",
            suggestedFix = "Verify the path or create the missing item first. Do not retry unchanged.",
            blocked = true,
        )
        val breaker = activity.loopBreaker!!
        assertTrue(breaker.blocked)
        assertEquals("file_info", breaker.toolName)
        assertEquals(2, breaker.failureCount)
        assertEquals("not_found", breaker.errorClass)
        val compact = activity.compactLine(2_100)
        assertTrue(compact.contains("loop breaker blocked file_info after 2 identical failures (not_found)"))
        assertTrue(compact.contains("fix: Verify the path"))
        val copy = activity.copyText(2_100)
        assertTrue(copy.contains("Blocked call: file_info (2 identical deterministic failures, not_found)"))
        assertTrue(copy.contains("Suggested fix: Verify the path"))
        val retry = breaker.instruction(LoopBreakerAction.RETRY_WITH_CHANGE)
        assertTrue(retry.contains("retry-with-change"))
        assertTrue(retry.contains("Verify the path"))
        assertTrue(retry.contains("Do not resend the identical call"))
        val skip = breaker.instruction(LoopBreakerAction.SKIP)
        assertTrue(skip.contains("tapped skip"))
        assertTrue(skip.contains("different approach"))
    }

    @Test fun armedLoopBreakerIsNotABlock() {
        val activity = requestActivity().toolLoopState(
            2_000, "read_file", 2, "armed: next identical deterministic failure blocked",
            "image_text_read", suggestedFix = "Use read_image.", blocked = false,
        )
        assertFalse(activity.loopBreaker!!.blocked)
        assertTrue(activity.copyText(2_100).contains("Loop-breaker call: read_file"))
    }

    @Test fun clockRepairRejectsZeroFutureMonotonicAndFormatsDays() {
        val now = 1798007000000L
        assertEquals(0, RunActivity.elapsedMs(now, 0))
        assertEquals(0, RunActivity.elapsedMs(now, now + 3600000))
        assertEquals(0, RunActivity.elapsedMs(now, 123456789L))
        assertEquals(93000, RunActivity.elapsedMs(now, now - 93000))
        assertEquals("1d 2h 3m", RunActivity.formatDuration(26L * 3600000 + 3 * 60000))
        assertFalse(RunActivity.formatDuration(now).contains("499423h"))
        val restored = RunActivity(turnStartedAt = 0)
        val repaired = RunActivity.repairClock(restored, now)
        assertEquals(now, repaired.turnStartedAt)
        assertTrue(repaired.detailLines(now).any { it.first == "Clock source" })
        assertTrue(repaired.copyText(now).contains("Turn start validity"))
        val future = RunActivity.repairClock(RunActivity(turnStartedAt = now + 86400000), now)
        assertEquals(now, future.turnStartedAt)
    }

    @Test fun expectedBackgroundWaitIsNotPossiblyStuck() {
        val call = ToolCallData("1", "bg_list", """{"wait_seconds":120}""")
        val activity = RunActivity(turnStartedAt = 1_000)
            .toolStarted(1_000, call, "Waiting for background job", RunActivity.toolMetadata(call, 1_000))
        assertFalse(activity.possiblyStuck(60_000))
        assertTrue(activity.possiblyStuck(130_000))
    }

    private fun shellActivity(now: Long = 1_000L): RunActivity {
        val call = ToolCallData("s1", "shell", """{"command":"sleep 300","access":"root","timeout_seconds":600}""")
        return RunActivity(turnStartedAt = now)
            .toolStarted(now, call, "Running shell", RunActivity.toolMetadata(call, now))
    }

    @Test fun heartbeatAloneDoesNotResetQuietClockOrHideHangGuardExpiry() {
        var activity = shellActivity()
        // Silent root shell heartbeats every second with no output/CPU proof.
        for (t in 2_000L..200_000L step 1_000L) {
            activity = activity.toolProgress(t, ToolProgressInfo(
                label = "Root shell running", outputBytes = 0, cpuProgress = null,
                processAlive = true, pid = 4242, heartbeat = true,
                limitation = "runner does not report output/CPU progress (older runner build)",
            ), "s1")
        }
        assertEquals(1_000L, activity.lastProgressAt)
        assertTrue(activity.possiblyStuck(200_000))
        val reason = activity.stuckReason(200_000)!!
        assertTrue(reason, reason.contains("CPU unknown"))
        assertTrue(reason, reason.contains("older runner build"))
        val copy = activity.copyText(200_000)
        assertTrue(copy, copy.contains("Watchdog basis: tool timeout (root shell)"))
        assertTrue(copy, copy.contains("HangGuard remaining: 0s"))
        assertTrue(copy, copy.contains("Tool pid: 4242"))
    }

    @Test fun cpuAdvancingSilentShellIsWorkingNotStuck() {
        var activity = shellActivity()
        activity = activity.toolProgress(100_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 0, cpuProgress = true,
            processAlive = true, pid = 4242, heartbeat = true), "s1")
        // 100s after proven CPU advance, still inside the 180s idle window.
        assertFalse(activity.possiblyStuck(200_000))
        assertEquals(RunVerdict.HEALTHY, activity.verdict(200_000))
    }

    @Test fun cpuFlatSilentShellNamesStrongerStuckEvidence() {
        var activity = shellActivity()
        activity = activity.toolProgress(50_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 0, cpuProgress = false,
            processAlive = true, pid = 4242, heartbeat = true), "s1")
        assertTrue(activity.possiblyStuck(200_000))
        val reason = activity.stuckReason(200_000)!!
        assertTrue(reason, reason.contains("no output and CPU flat"))
        assertTrue(reason, reason.contains("HangGuard idle window expired"))
    }

    @Test fun outputGrowthCountsAsProgress() {
        var activity = shellActivity()
        activity = activity.toolProgress(150_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 4096, cpuProgress = false,
            processAlive = true, heartbeat = true), "s1")
        assertEquals(150_000L, activity.lastProgressAt)
        assertFalse(activity.possiblyStuck(200_000))
    }

    @Test fun parallelShellsDiagnosedPerTool() {
        val first = ToolCallData("s1", "shell", """{"command":"a","access":"root","timeout_seconds":600}""")
        val second = ToolCallData("s2", "shell", """{"command":"b","access":"root","timeout_seconds":600}""")
        var activity = RunActivity(turnStartedAt = 1_000)
            .toolStarted(1_000, first, "Running shell", RunActivity.toolMetadata(first, 1_000))
            .toolStarted(5_000, second, "Running shell", RunActivity.toolMetadata(second, 5_000))
        // Second shell keeps producing output; first stays silent and flat.
        activity = activity.toolProgress(190_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 8192, cpuProgress = true,
            processAlive = true, pid = 222, heartbeat = true), "s2")
        activity = activity.toolProgress(190_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 0, cpuProgress = false,
            processAlive = true, pid = 111, heartbeat = true), "s1")
        assertTrue(activity.possiblyStuck(190_000))
        val reason = activity.stuckReason(190_000)!!
        assertTrue(reason, reason.contains("2 tools running"))
        val copy = activity.copyText(190_000)
        assertTrue(copy, copy.contains("Tool 1: shell via root shell"))
        assertTrue(copy, copy.contains("pid 111"))
        assertTrue(copy, copy.contains("Tool 2: shell via root shell"))
        assertTrue(copy, copy.contains("pid 222"))
        // Finishing the quiet tool clears the stuck verdict.
        activity = activity.toolFinished(191_000, "s1", "Running shell")
        assertFalse(activity.possiblyStuck(191_000))
        assertEquals(1, activity.tools.size)
    }

    @Test fun watchdogBasisNamesThresholdSource() {
        val request = requestActivity()
        assertTrue(request.copyText(2_000).contains("Watchdog basis: first-token threshold"))
        val streaming = request.stream(2_000, "thinking delta", thinkingChars = 10,
            streamGapThresholdMs = 75_000)
        assertTrue(streaming.copyText(3_000).contains("Watchdog basis: stream-gap threshold"))
        assertTrue(shellActivity().copyText(2_000)
            .contains("Watchdog basis: tool timeout (root shell)"))
    }

    @Test fun deviceFixtureFinishedSiblingsDoNotPoisonVerdict() {
        // Device 2026-12-23 14:52: skill_view + two root shells in one
        // batch; skill_view and the first shell finished quickly but
        // their state lingered until batch commit, so at turn 1m42 the
        // verdict read possibly-stuck on a finished shell (86s silence
        // past its 60s idle window) while the live shell had output 5s
        // ago. With finish-at-execution only the live shell remains.
        val skill = ToolCallData("t1", "skill_view", "{}")
        val shellA = ToolCallData("t2", "shell", """{"command":"a","access":"root","timeout_seconds":120}""")
        val shellB = ToolCallData("t3", "shell", """{"command":"b","access":"root","timeout_seconds":600}""")
        var activity = RunActivity(turnStartedAt = 0)
            .toolStarted(14_000, skill, "Running skill_view", RunActivity.toolMetadata(skill, 14_000))
            .toolStarted(15_000, shellA, "Running shell", RunActivity.toolMetadata(shellA, 15_000))
            .toolStarted(18_000, shellB, "Running shell", RunActivity.toolMetadata(shellB, 18_000))
            .toolFinished(16_000, "t1", "Running shell")
            .toolFinished(20_000, "t2", "Running shell")
        activity = activity.toolProgress(97_000, ToolProgressInfo(
            label = "Root shell running", outputBytes = 464, cpuProgress = false,
            cpuDeltaTicks = 5, processAlive = true, pid = 30340, heartbeat = true), "t3")
        val now = 102_000L
        assertEquals(1, activity.tools.size)
        assertFalse(activity.possiblyStuck(now))
        assertTrue(activity.verdict(now) != RunVerdict.POSSIBLY_STUCK)
        val copy = activity.copyText(now)
        assertTrue(copy, copy.contains("HangGuard idle window: 3m 0s"))
        assertFalse(copy, copy.contains("HangGuard remaining: 0s"))
        assertTrue(copy, copy.contains("CPU progress: no (flat between recent polls; +5 ticks since start"))
        assertTrue(copy, copy.contains("No-progress duration: 5s"))
    }
}
