package com.androidharness.app.data.update

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ForegroundUpdateChecksTest {
    @Test fun `temporary startup failure retries and reopening checks again after cooldown`() = runBlocking {
        var now = 0L
        var attempts = 0
        val checks = ForegroundUpdateChecks({ now }, listOf(0, 0, 0))
        checks.run { if (++attempts >= 2) UpdateCheckOutcome.SUCCESS else UpdateCheckOutcome.TRANSIENT_FAILURE }
        assertEquals(2, attempts)
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(2, attempts)
        // Success cooldown is 10 min (GitHub signed-out quota):
        // still suppressed at 60s, checks again after 10 min.
        now = 60_001
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(2, attempts)
        now = 600_001
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(3, attempts)
    }

    @Test fun `failed checks do not suppress the next foreground session`() = runBlocking {
        var attempts = 0
        val checks = ForegroundUpdateChecks({ 0 }, listOf(0, 0, 0))
        checks.run { attempts++; UpdateCheckOutcome.TRANSIENT_FAILURE }
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(4, attempts)
    }

    @Test fun `background cancellation releases checker for the next opening`() = runBlocking {
        val checks = ForegroundUpdateChecks({ 0 }, listOf(0))
        val entered = CompletableDeferred<Unit>()
        val pending = launch { checks.run { entered.complete(Unit); awaitCancellation() } }
        entered.await()
        var duplicate = false
        checks.run { duplicate = true; UpdateCheckOutcome.SUCCESS }
        assertFalse(duplicate)
        pending.cancelAndJoin()
        var retried = false
        checks.run { retried = true; UpdateCheckOutcome.SUCCESS }
        assertTrue(retried)
    }

    @Test fun `non-retryable failure sends once and suppresses the cooldown`() = runBlocking {
        var now = 0L
        var attempts = 0
        val checks = ForegroundUpdateChecks({ now }, listOf(0, 0, 0), nonRetryableCooldownMs = 900_000)
        checks.run { attempts++; UpdateCheckOutcome.NON_RETRYABLE_FAILURE }
        assertEquals(1, attempts)
        now = 60_001
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(1, attempts)
        now = 900_001
        checks.run { attempts++; UpdateCheckOutcome.SUCCESS }
        assertEquals(2, attempts)
    }

    @Test fun `http outcome classification is terminal for 4xx except 408`() {
        assertEquals(UpdateCheckOutcome.NON_RETRYABLE_FAILURE, ForegroundUpdateChecks.outcomeForHttp(403))
        assertEquals(UpdateCheckOutcome.NON_RETRYABLE_FAILURE, ForegroundUpdateChecks.outcomeForHttp(404))
        assertEquals(UpdateCheckOutcome.NON_RETRYABLE_FAILURE, ForegroundUpdateChecks.outcomeForHttp(429))
        assertEquals(UpdateCheckOutcome.TRANSIENT_FAILURE, ForegroundUpdateChecks.outcomeForHttp(408))
        assertEquals(UpdateCheckOutcome.TRANSIENT_FAILURE, ForegroundUpdateChecks.outcomeForHttp(503))
    }
}
