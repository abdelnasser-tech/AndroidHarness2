package com.androidharness.app.ui.chat

import com.androidharness.app.data.db.UsageEventEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnCostGuardTest {
    private val now = 1_700_000_000_000L
    private val model = "claude-sonnet-4" // $3/M input in the static table

    private fun row(
        input: Long,
        ageMinutes: Long,
        rowModel: String = model,
        cacheClass: String? = "main",
        rowId: Long = 1,
    ) = UsageEventEntity(
        rowId = rowId, sessionId = "s", providerName = "p", model = rowModel,
        inputTokens = input, outputTokens = 0, cachedTokens = input,
        createdAt = now - ageMinutes * 60_000L, cacheClass = cacheClass,
    )

    private fun evaluate(
        rows: List<UsageEventEntity>,
        estimate: Int? = null,
        acked: Set<String> = emptySet(),
    ) = TurnCostGuard.evaluate("s", rows, estimate, model, null, now, acked)

    @Test fun longIdleColdReturnWarns() {
        // Device shape: 586,182 tokens cold after a long gap.
        val warning = evaluate(listOf(row(586_182, ageMinutes = 339)))
        assertNotNull(warning)
        assertEquals(TurnCostGuard.Reason.LONG_IDLE, warning!!.reason)
        assertEquals(586_182L, warning.projectedTokens)
        assertTrue(warning.coldCostUsd > TurnCostGuard.THRESHOLD_USD)
        assertTrue(warning.warmCostUsd < warning.coldCostUsd)
        assertEquals(339L, warning.idleMinutes)
    }

    @Test fun recentWarmRowNeverWarns() {
        assertNull(evaluate(listOf(row(586_182, ageMinutes = 30))))
        // A recent keepalive ping is warm evidence too.
        assertNull(evaluate(listOf(
            row(586_182, ageMinutes = 400, rowId = 1),
            row(586_182, ageMinutes = 20, cacheClass = "keepalive", rowId = 2),
        )))
    }

    @Test fun modelChangeWarnsEvenWhenRecent() {
        val warning = evaluate(listOf(row(100_000, ageMinutes = 5, rowModel = "other-model")))
        assertEquals(TurnCostGuard.Reason.MODEL_CHANGED, warning?.reason)
    }

    @Test fun noPriorRequestWarnsOnlyAboveThreshold() {
        // $3/M: 6,666 tokens = $0.019998 stays silent, 6,667 warns.
        assertNull(evaluate(emptyList(), estimate = 6_666))
        val warning = evaluate(emptyList(), estimate = 6_667)
        assertEquals(TurnCostGuard.Reason.NO_PRIOR_REQUEST, warning?.reason)
        // Unknown size never warns.
        assertNull(evaluate(emptyList(), estimate = null))
    }

    @Test fun ackedEpisodeDoesNotRewarn() {
        val rows = listOf(row(586_182, ageMinutes = 339))
        val warning = evaluate(rows)!!
        assertNull(evaluate(rows, acked = setOf(warning.ackKey)))
    }

    @Test fun projectionUsesLargerOfEstimateAndLastRow() {
        val warning = evaluate(listOf(row(10_000, ageMinutes = 400)), estimate = 50_000)
        assertEquals(50_000L, warning?.projectedTokens)
    }
}
