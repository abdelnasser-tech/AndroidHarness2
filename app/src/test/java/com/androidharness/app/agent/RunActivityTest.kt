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
}
