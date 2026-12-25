package com.androidharness.app.ui.chat

import com.androidharness.app.data.db.UsageEventEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        provider: String = "p",
        session: String = "s",
    ) = UsageEventEntity(
        rowId = rowId, sessionId = session, providerName = provider, model = rowModel,
        inputTokens = input, outputTokens = 0, cachedTokens = input,
        createdAt = now - ageMinutes * 60_000L, cacheClass = cacheClass,
    )

    private fun evaluate(
        rows: List<UsageEventEntity>,
        estimate: Int? = null,
        acked: Set<String> = emptySet(),
        providerName: String? = null,
        historyTokens: Int? = null,
        sessionId: String? = "s",
    ) = TurnCostGuard.evaluate(sessionId, rows, estimate, model, null, now, acked,
        providerName = providerName, historyTokens = historyTokens)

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

    @Test fun switchBackToRecentlyWarmModelDoesNotWarn() {
        // Dual-planning alternates models every turn; the newest row
        // being another model must not hide this model's warm prefix.
        assertNull(evaluate(listOf(
            row(586_182, ageMinutes = 10, rowId = 1),
            row(586_182, ageMinutes = 5, rowModel = "other-model", rowId = 2),
        )))
    }

    @Test fun longIdleMeasuredFromSameModelRow() {
        val warning = evaluate(listOf(
            row(586_182, ageMinutes = 400, rowId = 1),
            row(586_182, ageMinutes = 5, rowModel = "other-model", rowId = 2),
        ))
        assertEquals(TurnCostGuard.Reason.LONG_IDLE, warning?.reason)
        assertEquals(400L, warning?.idleMinutes)
    }

    @Test fun providerSwitchSameModelWarns() {
        val warning = evaluate(
            listOf(row(586_182, ageMinutes = 5, provider = "old-endpoint")),
            providerName = "new-endpoint")
        assertEquals(TurnCostGuard.Reason.PROVIDER_CHANGED, warning?.reason)
        // Same provider stays warm; unnamed provider keeps old behavior.
        assertNull(evaluate(
            listOf(row(586_182, ageMinutes = 5, provider = "old-endpoint")),
            providerName = "old-endpoint"))
        assertNull(evaluate(listOf(row(586_182, ageMinutes = 5, provider = "old-endpoint"))))
    }

    @Test fun otherSessionRowsAreNotWarmEvidence() {
        // Stale rows from the previously open chat after a switch.
        val warning = evaluate(
            listOf(row(586_182, ageMinutes = 5, session = "other")),
            estimate = 586_182, historyTokens = 500_000)
        assertEquals(TurnCostGuard.Reason.NO_PRIOR_REQUEST, warning?.reason)
        // A brand-new unsaved chat ignores passed rows entirely.
        assertNull(evaluate(
            listOf(row(586_182, ageMinutes = 5)),
            estimate = 30_000, historyTokens = 0, sessionId = null))
    }

    @Test fun firstSendWarnsOnlyWithCompactableHistory() {
        // $3/M: a 30k system+tools prefix clears the money threshold
        // on every new chat, but compacting empty history cannot
        // shrink it, so no dialog.
        assertNull(evaluate(emptyList(), estimate = 30_000, historyTokens = 0))
        assertNull(evaluate(emptyList(), estimate = 90_000,
            historyTokens = TurnCostGuard.MIN_FIRST_SEND_HISTORY_TOKENS - 1))
        // Imported/forked chat: large history, compact-first helps.
        val warning = evaluate(emptyList(), estimate = 586_182, historyTokens = 550_000)
        assertEquals(TurnCostGuard.Reason.NO_PRIOR_REQUEST, warning?.reason)
    }

    @Test fun coldMissCostUsdPricesHugeContext() {
        // Sonnet $3/M: 400k cold re-bills $1.20.
        assertEquals(1.20, TurnCostGuard.coldMissCostUsd(model, 400_000, null)!!, 0.001)
        assertNull(TurnCostGuard.coldMissCostUsd(null, 400_000, null))
        assertNull(TurnCostGuard.coldMissCostUsd(model, 0, null))
    }

    @Test fun emberLongIdleAutoSendsWhenCompactionCostsMore() {
        // Device shape Dec 24: 288,521 tokens, 560 idle minutes,
        // Ember cold $0.0202 vs warm $0.0016. Compaction re-sends
        // the prefix to summarize, pays summary output, then pays
        // a cold post-fold prefix, so sending is cheaper. No ask.
        val emberRow = row(288_521, ageMinutes = 560, rowModel = "muse-ember-1.1")
        val warning = TurnCostGuard.evaluate(
            "s", listOf(emberRow), 288_521, "muse-ember-1.1", null, now,
            emptySet(), historyTokens = 200_000, fixedTokens = 88_521)
        assertNotNull(warning)
        assertEquals(TurnCostGuard.Action.SEND, warning!!.action)
        assertTrue(warning.expectedSendUsd < warning.expectedCompactUsd)
        assertTrue(warning.coldProbability in 0.80..0.85)
    }

    @Test fun expensiveLargeHistoryAutoCompacts() {
        // Sonnet 586k cold: summary + cold post-fold + cheap warm
        // carry of the shrunken prefix beats carrying 586k warm
        // for the horizon. Compact automatically, no ask.
        val warning = TurnCostGuard.evaluate(
            "s", listOf(row(586_182, ageMinutes = 560)), 586_182, model,
            null, now, emptySet(), historyTokens = 550_000,
            fixedTokens = 36_182)
        assertNotNull(warning)
        assertEquals(TurnCostGuard.Action.COMPACT, warning!!.action)
        assertTrue(warning.expectedCompactUsd < warning.expectedSendUsd)
        assertTrue(warning.postCompactTokens < warning.projectedTokens)
    }

    @Test fun identityChangeIsCertainColdIdleIsHazard() {
        assertEquals(1.0, TurnCostGuard.coldProbability(
            TurnCostGuard.Reason.MODEL_CHANGED, 5), 0.0)
        assertTrue(TurnCostGuard.coldProbability(
            TurnCostGuard.Reason.LONG_IDLE, 180) < 0.6)
        assertTrue(TurnCostGuard.coldProbability(
            TurnCostGuard.Reason.LONG_IDLE, 1_440) > 0.95)
    }

    @Test fun compaction155to46hit3423AutoSendsExactRegression() {
        // Dec 24 cache report: compaction folded history
        // 155 -> 46 messages, first post-fold request hit only
        // 34.23% at msg[0], keepalive queued overdue. Maximum
        // cache means the auto decision must price that post-fold
        // cold share, not assume compaction is free or warm.
        // Fixed system/tools are 34.23% of a 300k Ember prefix;
        // sending wins, no dialog, no destructive fold.
        val warning = TurnCostGuard.evaluate(
            "s", listOf(row(300_000, ageMinutes = 560,
                rowModel = "muse-ember-1.1")),
            300_000, "muse-ember-1.1", null, now, emptySet(),
            historyTokens = 197_310, fixedTokens = 102_690)
        assertNotNull(warning)
        assertEquals(TurnCostGuard.Action.SEND, warning!!.action)
        assertTrue(warning.expectedCompactUsd > warning.expectedSendUsd)
        assertTrue(warning.postCompactTokens > 102_690L)
    }

    @Test fun compaction814kHit4PercentExactPrefixOnlyHeadAutoSends() {
        // Dec 25: compaction 814k hit 4%, exact prefix only head.
        // Auto decision must not pay a cold 814k summary replay
        // when sending is cheaper expected cost; keepalive/routing/
        // retention are checked before any fold.
        val warning = TurnCostGuard.evaluate(
            "s", listOf(row(814_000, ageMinutes = 720,
                rowModel = "muse-ember-1.1")),
            814_000, "muse-ember-1.1", null, now, emptySet(),
            historyTokens = 781_440, fixedTokens = 32_560)
        assertNotNull(warning)
        assertEquals(TurnCostGuard.Action.SEND, warning!!.action)
    }
}
