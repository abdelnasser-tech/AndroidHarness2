package com.androidharness.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

class PausedReasonTest {
    /** The exact shape that made issue #102 unreadable: Gemini's raw 429 body. */
    private val gemini429 = """
        HTTP 429: {
          "error": {
            "code": 429,
            "message": "You exceeded your current quota, please check your plan and billing details.\nQuota exceeded for metric: generate_content_free_tier_input_token_count, limit: 250000, model: gemini-4-hydrogen",
            "status": "RESOURCE_EXHAUSTED"
          }
        }
    """.trimIndent()

    @Test fun `raw provider json becomes one readable lead`() {
        val summary = PausedReason.summary(gemini429)!!
        assertTrue(summary, summary.startsWith("HTTP 429 · You exceeded your current quota"))
        assertEquals(summary, 1, summary.lines().size)
        assertTrue(summary, summary.length <= PausedReason.SUMMARY_CHARS + "HTTP 429 · ".length + 1)
        assertTrue(PausedReason.hasMore(gemini429))
    }

    @Test fun `short plain reasons stay verbatim and hide details`() {
        val reason = "Cost unavailable for this model"
        assertEquals(reason, PausedReason.summary(reason))
        assertFalse(PausedReason.hasMore(reason))
        assertNull(PausedReason.summary(null))
        assertNull(PausedReason.summary("  \n "))
        assertFalse(PausedReason.hasMore(null))
    }

    @Test fun `long plain errors truncate and offer details`() {
        val reason = "The provider stopped responding. " + "retry later ".repeat(30)
        val summary = PausedReason.summary(reason)!!
        assertTrue(summary, summary.endsWith("…"))
        assertTrue(summary, summary.length <= PausedReason.SUMMARY_CHARS + 1)
        assertTrue(PausedReason.hasMore(reason))
    }

    @Test fun `multi line errors keep their first line on the card`() {
        val reason = "HTTP 500: upstream failed\nstack frame one\nstack frame two"
        assertEquals("HTTP 500 · upstream failed", PausedReason.summary(reason))
        assertTrue(PausedReason.hasMore(reason))
    }

    private val policyReason =
        "The provider filtered this prompt under its content policy " +
            "(code: content_policy_violation). Do not resend it unchanged"

    @Test fun `policy block gates resend to the same model only`() {
        // Continue / retry as-is, and an explicit pick of the blocked model.
        assertTrue(PausedReason.policyResendBlocked(policyReason, null, null, "meta", "ember"))
        assertTrue(PausedReason.policyResendBlocked(policyReason, "meta", "ember", "meta", "ember"))
        // Unknown target model on the blocked provider cannot prove a switch.
        assertTrue(PausedReason.policyResendBlocked(policyReason, "meta", null, "meta", "ember"))
        // Switching model or provider is the named recovery.
        assertFalse(PausedReason.policyResendBlocked(policyReason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.policyResendBlocked(policyReason, "other", "ember", "meta", "ember"))
        // No recorded blocked identity: an explicit pick is a switch,
        // but resending as-is still fails closed.
        assertFalse(PausedReason.policyResendBlocked(policyReason, "meta", "ember", null, null))
        assertTrue(PausedReason.policyResendBlocked(policyReason, null, null, null, null))
    }

    @Test fun `user blocked gates every model on the restricted provider`() {
        val reason = "HTTP 403 user_blocked: the API key has been restricted"
        assertTrue(PausedReason.isUserBlocked(reason))
        assertFalse(PausedReason.isUserBlocked(policyReason))
        assertTrue(PausedReason.policyResendBlocked(reason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.policyResendBlocked(reason, "other", "ember", "meta", "ember"))
        // Unprovable provider switch fails closed.
        assertTrue(PausedReason.policyResendBlocked(reason, "other", "ember", null, null))
    }

    @Test fun `non policy reasons never gate resend`() {
        assertFalse(PausedReason.policyResendBlocked("Stream stalled", null, null, "meta", "ember"))
        assertFalse(PausedReason.policyResendBlocked(null, "meta", "ember", "meta", "ember"))
        // The post-compaction note lifts the gate.
        assertFalse(PausedReason.policyResendBlocked(
            "Chat compacted after a content-policy block. Continuing sends the compacted history.",
            "meta", "ember", "meta", "ember"))
    }

    @Test fun `appending a new or edited message gates like a resend`() {
        // A brand-new typed message, and an edited one resent from its
        // truncation point, both carry the blocked history back to the
        // model that filtered it.
        assertTrue(PausedReason.appendBlocked(policyReason, "meta", "ember", "meta", "ember"))
        // An unprovable target model on the blocked provider fails closed.
        assertTrue(PausedReason.appendBlocked(policyReason, "meta", null, "meta", "ember"))
        // The named recoveries stay open: switch model or provider.
        assertFalse(PausedReason.appendBlocked(policyReason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.appendBlocked(policyReason, "other", "ember", "meta", "ember"))
        // No policy block (including the post-compaction note): appends flow.
        assertFalse(PausedReason.appendBlocked("Stream stalled", "meta", "ember", "meta", "ember"))
        assertFalse(PausedReason.appendBlocked(
            "Chat compacted after a content-policy block. Continuing sends the compacted history.",
            "meta", "ember", "meta", "ember"))
        assertFalse(PausedReason.appendBlocked(null, "meta", "ember", "meta", "ember"))
    }

    @Test fun `user blocked append gates every model on the restricted provider`() {
        val reason = "HTTP 403 user_blocked: the API key has been restricted"
        assertTrue(PausedReason.appendBlocked(reason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.appendBlocked(reason, "other", "ember", "meta", "ember"))
    }

    @Test fun `btw aside gates like an append`() {
        // A side question never joins the chat, but its wire request
        // carries the whole live/saved history: same gate as append.
        assertTrue(PausedReason.asideBlocked(policyReason, "meta", "ember", "meta", "ember"))
        assertTrue(PausedReason.asideBlocked(policyReason, "meta", null, "meta", "ember"))
        assertTrue(PausedReason.asideBlocked(policyReason, null, null, "meta", "ember"))
        // Provable switch stays open (cold context on the new target).
        assertFalse(PausedReason.asideBlocked(policyReason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.asideBlocked(policyReason, "other", "ember", "meta", "ember"))
        // No block / post-compaction note: asides flow.
        assertFalse(PausedReason.asideBlocked("Stream stalled", "meta", "ember", "meta", "ember"))
        assertFalse(PausedReason.asideBlocked(
            "Chat compacted after a content-policy block. Continuing sends the compacted history.",
            "meta", "ember", "meta", "ember"))
        assertFalse(PausedReason.asideBlocked(null, "meta", "ember", "meta", "ember"))
    }

    @Test fun `user blocked aside gates every model on the restricted provider`() {
        val reason = "HTTP 403 user_blocked: the API key has been restricted"
        assertTrue(PausedReason.asideBlocked(reason, "meta", "spark", "meta", "ember"))
        assertFalse(PausedReason.asideBlocked(reason, "other", "ember", "meta", "ember"))
    }

    @Test fun `compact route never sends the literal slash command in chat mode`() {
        // Chat has no /compact command; the literal text would append
        // as a plain message to the (possibly policy-blocked) history.
        assertEquals(PausedReason.CompactRoute.CHAT, PausedReason.compactRoute(isChat = true))
        assertEquals(PausedReason.CompactRoute.SLASH, PausedReason.compactRoute(isChat = false))
    }

    @Test fun `a string error field is used as the lead`() {
        val reason = "{\"error\":\"quota exhausted\"}"
        assertEquals("quota exhausted", PausedReason.summary(reason))
        assertTrue(PausedReason.hasMore(reason))
    }

    @Test fun `recovery plan offers history changing steps while still blocked`() {
        val plan = PausedReason.recoveryPlan(policyReason, "meta", "ember", "meta", "ember",
            compactAvailable = true, dropAvailable = true)
        assertTrue(plan.policyBlocked)
        assertFalse(plan.userBlocked)
        assertEquals(setOf(PausedReason.RecoveryAction.COMPACT,
            PausedReason.RecoveryAction.DROP_LAST_TOOL_RESULT,
            PausedReason.RecoveryAction.SWITCH_MODEL), plan.actions)
        // Unavailable steps are not offered; switch always is.
        val bare = PausedReason.recoveryPlan(policyReason, "meta", "ember", "meta", "ember",
            compactAvailable = false, dropAvailable = false)
        assertEquals(setOf(PausedReason.RecoveryAction.SWITCH_MODEL), bare.actions)
    }

    @Test fun `recovery plan reopens resume after a provable switch`() {
        // The card previously hid Resume forever, even after the user
        // did exactly what the gate dialog told them to do.
        val plan = PausedReason.recoveryPlan(policyReason, "meta", "spark", "meta", "ember")
        assertEquals(setOf(PausedReason.RecoveryAction.RESUME), plan.actions)
        val other = PausedReason.recoveryPlan(policyReason, "other", "ember", "meta", "ember")
        assertEquals(setOf(PausedReason.RecoveryAction.RESUME), other.actions)
    }

    @Test fun `user blocked plan offers only switching provider`() {
        val reason = "The provider restricted this API key after repeated " +
            "content-policy violations (HTTP 403; code: user_blocked)."
        assertTrue(PausedReason.isUserBlocked(reason))
        // Same provider, any model: compact/drop would contact the
        // restricted provider again, so neither is offered.
        val plan = PausedReason.recoveryPlan(reason, "meta", "spark", "meta", "ember",
            compactAvailable = true, dropAvailable = true)
        assertTrue(plan.userBlocked)
        assertEquals(setOf(PausedReason.RecoveryAction.SWITCH_PROVIDER), plan.actions)
        // A different provider reopens resume.
        val switched = PausedReason.recoveryPlan(reason, "other", "ember", "meta", "ember")
        assertEquals(setOf(PausedReason.RecoveryAction.RESUME), switched.actions)
    }

    @Test fun `restricted provider id only after user blocked`() {
        val reason = "HTTP 403 user_blocked: the API key has been restricted"
        // Recorded blocked provider wins, even after switching away:
        // the picker must keep hiding the restricted provider, not
        // the provider the user switched to.
        assertEquals("meta", PausedReason.restrictedProviderId(reason, "meta", "other"))
        // No recorded identity: the still-active provider is the
        // restricted one; a blank record falls through the same way.
        assertEquals("meta", PausedReason.restrictedProviderId(reason, null, "meta"))
        assertEquals("meta", PausedReason.restrictedProviderId(reason, " ", "meta"))
        assertNull(PausedReason.restrictedProviderId(reason, null, null))
        // Plain policy blocks and ordinary pauses restrict nothing.
        assertNull(PausedReason.restrictedProviderId(policyReason, "meta", "meta"))
        assertNull(PausedReason.restrictedProviderId("Stream stalled", "meta", "meta"))
        assertNull(PausedReason.restrictedProviderId(null, "meta", "meta"))
    }

    @Test fun `manual compaction gates only onto the restricted provider`() {
        val reason = "HTTP 403 user_blocked: the API key has been restricted"
        // Typed /compact, cache-panel adopt and every other manual
        // route summarize on the active provider by default: that
        // resends the whole history to the restricted key.
        assertTrue(PausedReason.compactionBlocked(reason, "meta", "meta"))
        // A MEMORY override (or a switched active provider) on
        // another provider is the switch recovery and stays open.
        assertFalse(PausedReason.compactionBlocked(reason, "other", "meta"))
        // Unprovable destinations fail closed.
        assertTrue(PausedReason.compactionBlocked(reason, "other", null))
        assertTrue(PausedReason.compactionBlocked(reason, null, "meta"))
        assertTrue(PausedReason.compactionBlocked(reason, " ", "meta"))
        // Plain policy block: compaction is the named recovery.
        assertFalse(PausedReason.compactionBlocked(policyReason, "meta", "meta"))
        assertFalse(PausedReason.compactionBlocked("Stream stalled", "meta", "meta"))
        assertFalse(PausedReason.compactionBlocked(
            "Chat compacted after a content-policy block. Continuing sends the compacted history.",
            "meta", "meta"))
        assertFalse(PausedReason.compactionBlocked(null, "meta", "meta"))
    }

    @Test fun `non policy plan is plain resume`() {
        val plan = PausedReason.recoveryPlan("Stream stalled", "meta", "ember", "meta", "ember")
        assertFalse(plan.policyBlocked)
        assertEquals(setOf(PausedReason.RecoveryAction.RESUME), plan.actions)
    }
}
