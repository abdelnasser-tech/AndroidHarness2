package com.androidharness.app.ui.chat

import com.androidharness.app.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import com.androidharness.app.core.CopyText
import com.androidharness.app.ui.common.copyToClipboard
import com.androidharness.app.ui.common.shareText
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ModelsDev
import com.androidharness.app.ui.theme.LocalStatusColors
import java.util.Locale

/**
 * Headline outcome semantics, shared by the per-request counts, the
 * summary label, and the pill so they can never disagree with the exact
 * percent beside them: a hit is at least 90 percent cached (the same
 * high-hit bar problem classification uses), a partial is some cached
 * tokens below that bar, and a miss is exactly zero. Counting any
 * cached>0 as a hit called 1 cached token of 300,000 a hit beside a
 * <0.01 percent headline. Problem classification stays event-based and
 * separate: a healthy append at 89 percent counts partial here without
 * becoming a problem row.
 */
internal fun isCacheHit(cached: Long, input: Long): Boolean =
    input > 0 && cached * 100 >= input * 90

internal fun isCachePartial(cached: Long, input: Long): Boolean =
    input > 0 && cached > 0 && !isCacheHit(cached, input)

internal data class CacheUsageSummary(
    val input: Long,
    val cached: Long,
    val hits: Int,
    val partials: Int,
    val misses: Int,
    val unknown: Int,
    val noSupport: Int = 0,
) {
    val rate: Double? get() = if (input > 0) cached * 100.0 / input else null
    val label: String get() = when {
        noSupport > 0 && hits == 0 && partials == 0 && misses == 0 ->
            "No cache support \u00b7 expected"
        rate == null -> "Cache unavailable"
        cached == 0L -> "Cache missed"
        isCacheHit(cached, input) -> "Cache hit · ${cachePercentage(cached, input)}%"
        else -> "Cache partial · ${cachePercentage(cached, input)}%"
    } + if (unknown > 0 && rate != null) " · partial data" else ""

    /** Request counts under the same semantics as [label]. */
    val countsLabel: String
        get() = "$hits hits (\u226590%) · $partials partial · $misses misses" +
            (if (unknown > 0) " · $unknown unreported" else "") +
            if (noSupport > 0) " · $noSupport no cache support" else ""
}

/** Two decimals, reserving 100% for a fully cached prompt and 0% for a true miss. */
internal fun cachePercentage(cached: Long, input: Long): String = when {
    // A true zero is 0%, never "<0.01%": that label is reserved for a
    // nonzero cached count too small to show at two decimals. The panel
    // headline and stats screen call this directly on cold summaries,
    // where "<0.01%" beside "Cache missed" was a lying counter.
    cached <= 0L || input <= 0L -> "0"
    cached == input -> "100"
    cached * 100.0 / input < 0.01 -> "<0.01"
    else -> java.math.BigDecimal.valueOf(cached).multiply(java.math.BigDecimal.valueOf(100))
        .divide(java.math.BigDecimal.valueOf(input), 2, java.math.RoundingMode.HALF_UP)
        .min(java.math.BigDecimal("99.99"))
        .stripTrailingZeros().toPlainString()
}

/**
 * Cache classes that share the session's main prefix. Legacy rows recorded
 * before diagnostics existed have a null class and count as main. Every
 * other class (compaction, subagent, vision, keepalive, aside, ...) runs
 * under its own prefix class: its rows stay in cost totals and get their
 * own labeled row, but they never move the headline hit rate or turn the
 * pill into a miss alarm.
 */
internal val MAIN_CACHE_CLASSES = setOf("main", "code", "chat")

internal fun isMainCacheRow(row: UsageEventEntity): Boolean =
    row.cacheClass == null || row.cacheClass in MAIN_CACHE_CLASSES

/** Display label for an auxiliary row, null for main rows. */
internal fun cacheClassLabel(row: UsageEventEntity): String? {
    val cls = row.cacheClass ?: return null
    if (cls in MAIN_CACHE_CLASSES) return null
    return when (cls) {
        "compaction" -> "Compaction"
        "subagent" -> "Subagent"
        "vision" -> "Vision"
        "keepalive" -> "Keepalive"
        "web_search" -> "Web search"
        "tool_calls" -> "Tool calls"
        else -> cls.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

/**
 * Human reason for a low cache hit, from the sanitized composite firstDiff
 * persisted on the usage row, matched component by component. Null when the
 * hit was high. "none", "append(+n)", and a legacy
 * user-tail-only diff mean the prefix was stable: the uncached share there
 * is normally just the newly appended output and tool results (a large new
 * result alone drops an append-only request under 90 percent), plus
 * provider cache-block rounding at the tail, where the last partial block
 * is not reusable until it fills. That is not idle eviction, and the label
 * must not claim it is; only a low or cold restart row points at eviction or routing.
 * Auxiliary rows are explained as their own prefix class, except
 * compaction: a warm
 * compaction replays the main prefix, so its label states warm or the
 * exact cold reason.
 */
/**
 * Cache explanations are sentences in the panel, so each one ends with a
 * period. Component phrases are joined with semicolons and carry no
 * period of their own; this adds the terminal one exactly once.
 */
internal fun cacheExplanationWithPeriod(text: String): String =
    if (text.endsWith(".")) text else "$text."

private fun identityField(identity: String?, name: String): String? =
    identity?.split(';')?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.takeIf { it.isNotBlank() }

/** Tool-schema changes held for the next fold, as recorded on a request row. */
internal data class PendingToolSchemaFold(val count: Int, val names: List<String>) {
    /** Pending schemas the names list does not show (capped or legacy rows). */
    val moreCount: Int get() = (count - names.size).coerceAtLeast(0)

    /**
     * Names as shown beside [count]: every recorded full name, plus an
     * explicit "+N more" for the remainder, so the count always equals
     * the names shown plus the remainder. Legacy rows recorded under
     * the old 8-name cap (count 9, eight names) read "+1 more" instead
     * of silently disagreeing with their own count.
     */
    fun namesLabel(): String = (names + listOfNotNull(
        moreCount.takeIf { it > 0 }?.let { "+$it more" },
    )).joinToString(", ")
}

/**
 * Latest pending-schema state in [rows]: the last main row decides.
 * Aux rows never carry the field and must not clear it; a later main
 * row without it means adoption happened and stale counts must not
 * resurface.
 */
internal fun pendingToolSchemaFold(rows: List<UsageEventEntity>): PendingToolSchemaFold? {
    val row = rows.lastOrNull(::isMainCacheRow) ?: return null
    val count = (identityField(row.cacheIdentity, "toolSchemaFrozenPending")
        ?: identityField(row.cacheIdentity, "toolSchemaPendingFold"))
        ?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val names = (identityField(row.cacheIdentity, "toolSchemaFrozenPendingNames")
            ?: identityField(row.cacheIdentity, "toolSchemaPendingFoldNames"))
        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?.distinct()
        .orEmpty()
    // A recorded count below the names actually shown (corrupt or
    // hand-edited row) must not headline fewer schemas than it lists.
    return PendingToolSchemaFold(maxOf(count, names.size), names)
}

/**
 * Cold return after an app update plus a long idle gap: one
 * expected one-time cold, not three problems. On device
 * (122->125, 339 idle minutes, 0 of 342,201 cached, system/tools
 * same, append-only) the row headlined restart + params/routing
 * + cold and repeated the routing sentence twice, though params
 * were same and the routing-key change was the upgrade itself
 * (key derivation changes across builds route once to a cold
 * backend; 24h retention is a hint and nothing pinged during
 * the gap). Returns (oldVersion, newVersion, idleMinutes) when
 * the identity proves update + >=120 idle minutes + cold main
 * row; the next request re-warms under the new build.
 */
internal fun upgradeReturn(row: UsageEventEntity): Triple<String, String, Int>? {
    if (row.cachedTokens > 0 || !isMainCacheRow(row)) return null
    val identity = row.cacheIdentity ?: return null
    val version = identityField(identity, "appVersion")
        ?.split("->")?.takeIf { it.size == 2 && it[0] != it[1] }
        ?: return null
    if (identityField(identity, "appVersionChanged") != "1") return null
    val idle = identityField(identity, "idleMin")?.toIntOrNull()
        ?.takeIf { it >= 120 } ?: return null
    return Triple(version[0], version[1], idle)
}

/**
 * Keepalive could not ping because the exact prefix was
 * unavailable after the restart. The stop that ended the idle
 * period may sit in keepalivePriorStop (a later new-turn stop
 * overwrote keepaliveStop) or still be keepaliveStop itself;
 * both fields carry the same bounded camel token, whose suffix
 * varies (AfterProcessRestart, ...NoSnapshot), so match the
 * exactPrefixUnavailable head only.
 */
private fun exactPrefixUnavailableStop(identity: String?): Boolean =
    listOf("keepalivePriorStop", "keepaliveStop").any { field ->
        identityField(identity, field)
            ?.startsWith("exactPrefixUnavailable") == true
    }

/**
 * Keepalive stopped because its ping failed with HTTP 400 and was
 * not retried. Returns the full recorded stop token so the cold
 * label can name the cause without truncating the reason; the
 * token may carry provider detail after the Http400 head.
 */
private fun keepaliveHttp400Stop(identity: String?): String? {
    val token = listOf("keepalivePriorStop", "keepaliveStop")
        .firstNotNullOfOrNull { field ->
            identityField(identity, field)?.takeIf {
                it.startsWith("pingFailedNotRetriedHttp400") ||
                    it.startsWith("pingFailedHttp400")
            }
        }
    if (token != null) return token
    // Structured capture (4.1-102): HTTP status in its own field.
    return if (identityField(identity, "keepaliveStopHttp") == "400") {
        listOf("keepalivePriorStop", "keepaliveStop")
            .firstNotNullOfOrNull { identityField(identity, it) }
            ?: "pingFailedHttp400"
    } else null
}

/**
 * Prefix persistence identity across the restart/update: the
 * frozen system, tool set, and routing key all recorded
 * unchanged versus the last sent main request. Without all
 * three proven same, a cold return cannot be attributed to the
 * keepalive gap over a local prefix or routing change.
 */
private fun prefixIdentityUnchanged(identity: String?): Boolean =
    identityField(identity, "system") == "same" &&
        identityField(identity, "tools") == "same" &&
        identityField(identity, "routingKey") == "same"

/**
 * Bounded history divergence beside a restart: a recorded
 * message change within 32 messages of the previous tail beside
 * append growth (msg[99] of 102->105), or count growth alone.
 * A deep or shrinking divergence is a real local rewrite and
 * never qualifies, however the keepalive gap is recorded.
 */
private fun boundedRestartHistory(components: List<String>): Boolean {
    val counts = components.firstNotNullOfOrNull {
        Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(it)
    } ?: return false
    val from = counts.groupValues[1].toInt()
    val to = counts.groupValues[2].toInt()
    if (to <= from) return false
    val index = components.firstNotNullOfOrNull {
        Regex("""msg\[(\d+)]\([A-Z]+\)""").matchEntire(it)
            ?.groupValues?.get(1)?.toIntOrNull()
    } ?: return true
    return index >= 16 && from - index in 1..32
}

private val KEEPALIVE_CAP_LABELS = mapOf(
    "cachedSpendBudget" to "the cached-spend budget",
    "durationCap" to "the 30h duration cap",
    "maxPingsCap" to "the max-pings cap",
    "hardCostCap" to "the hard cost cap",
    "globalCostCap" to "the global cost cap",
)

/**
 * Proven cold-after-idle: identity same and append-only, and the
 * recorded keepalive stop names the exact cap that ended pinging
 * before this request. On device: 604 idle minutes, 26 full-hit
 * pings, budget spent, stop 341 minutes before return, then
 * 0 of 365,854 cached with every identity field same. That row
 * headlined "restart/provider switch", which names neither the
 * idle gap nor the cap and invites blaming the restart. Returns
 * cap label to stopped-age minutes (null age when unrecorded), or
 * null when identity or the cap is not proven. A legacy generic
 * prior stop cannot name its cap retroactively and says so.
 */
internal fun coldAfterIdleCap(row: UsageEventEntity): Pair<String, Int?>? {
    val identity = row.cacheIdentity ?: return null
    if (identityField(identity, "divergenceClass") != "appendOnly") return null
    if (identityField(identity, "system") != "same") return null
    if (identityField(identity, "tools") != "same") return null
    val cap = identityField(identity, "keepaliveStopCap")
        ?.let { KEEPALIVE_CAP_LABELS[it] }
        ?: if (identityField(identity, "keepalivePriorStop") ==
            "pingDurationOrCostCapReached") {
            "a keepalive cap (exact cap not recorded by that build)"
        } else return null
    val stoppedAge = identityField(identity, "keepaliveStoppedAgeMin")
        ?.toIntOrNull()?.takeIf { it >= 0 }
        ?: identityField(identity, "keepaliveLastAgeMin")
            ?.toIntOrNull()?.takeIf { it >= 0 }
    return cap to stoppedAge
}

internal fun cacheMissReason(row: UsageEventEntity, force: Boolean = false): String? {
    // Upgrade + long idle: one plain explanation, no stacked
    // restart/routing/cold phrases for the same event.
    upgradeReturn(row)?.let { (from, to, idle) ->
        if (!force && row.cachedTokens * 100 >= row.inputTokens * 90) return null
        val identity = row.cacheIdentity
        val components = CacheDiagnostics.firstDiffComponents(row.firstDiff)
        // Keepalive ping failed HTTP 400 and was not retried, with
        // system/tools/routing proven unchanged and append-only
        // history: name that recorded failure as the reason nothing
        // held the prefix warm, instead of a generic expected-once
        // upgrade return. The full stop token stays untruncated.
        val http400Stop = keepaliveHttp400Stop(identity)
        if (http400Stop != null && prefixIdentityUnchanged(identity) &&
            identityField(identity, "divergenceClass") == "appendOnly") {
            val pings = identityField(identity, "keepalivePings")
            val chats = identityField(identity, "keepaliveChats")
            val covered = identityField(identity, "keepaliveCoveredNow")
            val coverage = listOfNotNull(
                pings?.let { "$it pings sent" },
                chats?.let { "$it keepalive chats" },
                covered?.let { "covered now $it" },
            ).joinToString(", ")
            return "Cold after update ($from->$to) and $idle idle minutes: " +
                "keepalive stopped after its ping failed with HTTP 400 and " +
                "was not retried ($http400Stop)" +
                (if (coverage.isNotEmpty()) ", with $coverage" else "") +
                ", so nothing held the prefix warm across the gap. " +
                "System, tools, and routing key are recorded unchanged " +
                "and history is append-only. Provider expiry or eviction " +
                "during the unpinged gap is inferred, not proven; this " +
                "request re-warms it and keepalive re-arms from here. " +
                "Identity: $identity."
        }
        // Dec 25 device row: cold 0% after update, 535 idle
        // minutes, keepalive exactPrefixUnavailable, restart
        // divergence at msg[99], system/tools/routing recorded
        // unchanged. The generic upgrade text blamed a changed
        // cache key the identity disproves and never named the
        // exact-prefix gap in plain language, masking the cause
        // behind restart/history. Name the recorded facts only:
        // unchanged head, bounded history divergence, unpinged
        // gap; expiry/eviction and cold routing stay candidates.
        if (exactPrefixUnavailableStop(identity)) {
            val msg = components.firstOrNull { it.startsWith("msg[") }
            val counts = components.firstNotNullOfOrNull {
                Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(it)
            }
            val divergence = when {
                msg != null && counts != null -> {
                    val index = Regex("""msg\[(\d+)]""").find(msg)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    val prev = counts.groupValues[1].toInt()
                    val distance = index?.let { prev - it }
                    "; the recorded history divergence at $msg" +
                        (if (distance != null) {
                            ", $distance messages from the previous tail " +
                                "($prev->${counts.groupValues[2]})"
                        } else "") +
                        ", does not explain 0 cached on the unchanged head"
                }
                msg != null ->
                    "; the recorded history divergence at $msg does not " +
                        "explain 0 cached on the unchanged head"
                else -> ""
            }
            val unchanged = if (prefixIdentityUnchanged(identity)) {
                " System, tools, and routing key are recorded unchanged" +
                    divergence + "."
            } else if (identityField(identity, "routingKey") == "changed") {
                " The routing key is recorded changed across the update."
            } else ""
            return "Cold after update ($from->$to) and $idle idle minutes: " +
                "expected once. Keepalive could not ping after the restart " +
                "because the exact prefix was unavailable " +
                "(exactPrefixUnavailable), so nothing held the prefix warm " +
                "across the gap and the whole prefix re-billed uncached." +
                unchanged +
                " Provider expiry or eviction during the unpinged gap and " +
                "cold routing are candidates, not a proven cause; this " +
                "request re-warms it and keepalive re-arms from here. " +
                "Identity: $identity."
        }
        if (identityField(identity, "routingKey") == "same") {
            return "Cold after update ($from->$to) and $idle idle minutes: " +
                "expected once. The routing key is recorded unchanged and " +
                "nothing held the prefix warm across the gap, so the whole " +
                "prefix re-billed uncached; this request re-warms it and " +
                "keepalive re-arms from here. Identity: $identity."
        }
        return "Cold after update ($from->$to) and $idle idle minutes: " +
            "expected once. The new build may route with a changed cache " +
            "key and nothing held the prefix warm across the gap, so the " +
            "whole prefix re-billed uncached; this request re-warms it " +
            "and keepalive re-arms from here. Identity: $identity."
    }
    val reason = cacheMissReasonCore(row, force) ?: return null
    val identity = row.cacheIdentity?.takeIf { it.isNotBlank() } ?: return reason
    val lowOrCold = row.cachedTokens * 100 < row.inputTokens * 90
    if (!lowOrCold) return reason
    val divergence = when {
        "divergenceClass=localMutation" in identity ->
            " Proven local mutation: the recorded prefix changed at the named index."
        "divergenceClass=toolsChanged" in identity ->
            " Tools changed before history, so the prefix diverged at the named tools index. This is a local tools change, not provider eviction." +
                if ("tail=changed" in identity)
                    " Tail also changed: ephemeral tail content or placement after history, which does not bust the prefix before it."
                else ""
        "divergenceClass=systemChanged" in identity ->
            " System changed before tools and history, so the prefix diverged locally, not by provider eviction. " +
                "Volatile-only skill-catalog, worldbook, and file-body changes are deferred while the frozen " +
                "system is pinned, so this was an intentional non-volatile rebuild or a different frozen " +
                "snapshot adopted after restart/new session, not routine volatile churn."
        // One cause, one line: when the component phrase in the core
        // reason already names the change (key/params/provider-switch
        // component), the divergence sentence must not restate it —
        // on device the routing cause printed twice back to back.
        // Only the eviction caveat the component phrase lacks is kept.
        "divergenceClass=providerChanged" in identity ->
            if ("firstRequestProviderSwitch" in
                CacheDiagnostics.firstDiffComponents(row.firstDiff)) {
                " That recorded change explains the miss; provider eviction " +
                    "is not proven."
            } else {
                " Provider endpoint, model, or wire protocol changed since the previous " +
                    "request, so a cold prefix is expected from that recorded change, " +
                    "not provider eviction."
            }
        "divergenceClass=routingChanged" in identity ->
            if ("key" in CacheDiagnostics.firstDiffComponents(row.firstDiff)) {
                " That recorded change explains the miss; provider eviction " +
                    "is not proven."
            } else {
                " Cache routing key, key identity, or strip level changed since the " +
                    "previous request, so it may have routed to a backend without the " +
                    "warm prefix. That recorded change explains the miss; provider " +
                    "eviction is not proven."
            }
        "divergenceClass=paramsChanged" in identity ->
            if ("params" in CacheDiagnostics.firstDiffComponents(row.firstDiff)) {
                " That recorded change, not proven provider eviction, is the " +
                    "first explanation to check."
            } else {
                " Request parameters or headers changed since the previous request. " +
                    "That recorded change, not proven provider eviction, is the " +
                    "first explanation to check."
            }
        "divergenceClass=appendOnly" in identity ->
            " No proven local change: system and tools are proven same and history " +
                "is append-only. The cause is not proven by this record; provider " +
                "expiry or eviction and cold routing are possibilities, not a " +
                "finding." +
                if ("tail=changed" in identity)
                    " Tail changed only as ephemeral tail after history, which does not bust the prefix before it."
                else ""
        "divergenceClass=legacyUnknown" in identity ->
            " The previous snapshot cannot prove system, tools, and history were " +
                "unchanged, so the cause is unknown; this record does not prove " +
                "provider eviction or a local rewrite."
        else -> ""
    }
    val coldAfterIdle = coldAfterIdleCap(row)?.let { (cap, stoppedAge) ->
        val idle = identityField(identity, "idleMin")?.toIntOrNull()
            ?.takeIf { it >= 0 }
        buildString {
            append(" Cold after idle")
            if (idle != null) append(" ($idle idle minutes)")
            append(": identity same and history append-only, and keepalive stopped on ")
            append(cap)
            if (stoppedAge != null) append(" $stoppedAge min before this request")
            append("; provider expiry or eviction during the unpinged gap is ")
            append("inferred, not proven, and 24h retention is a hint, not a guarantee.")
        }
    }.orEmpty()
    // Cold whole-prefix miss on the first request after an app
    // update, identity proven same and append-only, keepalive having
    // stopped because the exact prefix was unavailable after the
    // restart: name the update restart and the keepalive gap as
    // candidates. On device (112->113, 0 of 443,820 cached, idle 35m,
    // one 99.4% ping 151m earlier, prior stop
    // exactPrefixUnavailableAfterProcessRestart) the row read as a
    // generic restart/provider switch, which names neither. Cause
    // stays unproven: provider expiry/eviction, cold routing, and any
    // wire field identity did not hash remain possibilities.
    val versionChange = identityField(identity, "appVersion")
        ?.split("->")?.takeIf { it.size == 2 && it[0] != it[1] }
    val coldAfterUpdateComponents =
        CacheDiagnostics.firstDiffComponents(row.firstDiff)
    val coldAfterUpdate = if (versionChange != null &&
        row.cachedTokens <= 0L &&
        exactPrefixUnavailableStop(identity) &&
        (identityField(identity, "divergenceClass") == "appendOnly" ||
            // Bounded restart history divergence (msg[99] beside
            // append growth) with system/tools/routing proven
            // unchanged is the same unpinged-gap event; the
            // divergence alone does not explain 0 cached on the
            // unchanged head. Deep/shrinking divergence, or any
            // system/tools/routing change, keeps its own kinds
            // and earns no cold-after-update claim here.
            (prefixIdentityUnchanged(identity) &&
                boundedRestartHistory(coldAfterUpdateComponents)))) {
        val stoppedAge = identityField(identity, "keepaliveStoppedAgeMin")
            ?.toIntOrNull()?.takeIf { it >= 0 }
        buildString {
            append(" Cold after update (${versionChange[0]}->${versionChange[1]}):")
            if (identityField(identity, "divergenceClass") == "appendOnly") {
                append(" identity same and history append-only, but keepalive could")
            } else {
                append(" system, tools, and routing key recorded unchanged,")
                coldAfterUpdateComponents.firstOrNull { it.startsWith("msg[") }
                    ?.let { append(" history divergence at $it,") }
                append(" but keepalive could")
            }
            append(" not ping after the restart because the exact prefix was")
            append(" unavailable (exactPrefixUnavailable)")
            if (stoppedAge != null) append(" (stopped $stoppedAge min before this request)")
            append(", so nothing held the prefix warm across the update.")
            append(" The update restart and that keepalive gap are candidates,")
            append(" not a proven cause; provider expiry or eviction and cold")
            append(" routing remain possibilities.")
        }
    } else ""
    return "$reason$divergence$coldAfterIdle$coldAfterUpdate Identity: $identity."
}

private fun cacheMissReasonCore(row: UsageEventEntity, force: Boolean = false): String? {
    if (!validCacheUsage(row)) return null
    if (!force && row.cachedTokens * 100 >= row.inputTokens * 90) return null
    // Composite labels match by component, never by whole string: a
    // wrapper (firstRequestRestart, compaction, shrink) keeps its
    // underlying diff beside it, and each component earns its phrase.
    val components = CacheDiagnostics.firstDiffComponents(row.firstDiff)
    val label = cacheClassLabel(row)
    // A high hit proves the prefix stayed warm, so a restart or provider
    // switch beside it must not claim idle eviction or cold routing.
    // That wording is reserved for a low or cold hit (and, in the panel,
    // the separate cached-token drop note).
    val highHit = row.cachedTokens * 100 >= row.inputTokens * 90
    if (row.cacheClass == "compaction") {
        return cacheExplanationWithPeriod(compactionMissReason(row, components, highHit))
    }
    // Main rows carry the recorded strip level as its own reason, even
    // when the diff itself is stable, append-only, or unrecorded: a
    // stripped routing key or retention field is a cold-routing cause
    // the prefix diff alone cannot see. The strip component phrase is
    // then redundant and drops out in favor of the level sentence.
    val stripReason = if (label == null) mainStripReason(row) else null
    val base = componentPhrases(components, suppressStrip = stripReason != null, highHit = highHit, row = row)
    val withStrip = when {
        base == null -> stripReason
        stripReason == null -> base
        else -> "$base. $stripReason"
    }
    if (label == null) {
        if (withStrip == null && force && row.cachedTokens <= 0) {
            return "Cold cache with no recorded prefix diff: the provider served " +
                "nothing from cache and the cause is unknown from this record. " +
                "Expiry or eviction, cold routing, and a prefix change before " +
                "recording are possibilities, none of them proven."
        }
        if (withStrip == null && components.isEmpty() &&
            row.cachedTokens * 100 < row.inputTokens * 90) {
            return "Low cache hit with no recorded prefix diff: this record " +
                "cannot prove whether the prefix changed, so the cause is " +
                "unknown. A prefix change before recording, provider expiry " +
                "or eviction, and cold routing are possibilities, none of " +
                "them proven."
        }
        return withStrip?.let(::cacheExplanationWithPeriod)
    }
    if (row.cacheClass == "keepalive" && withStrip != null) {
        return cacheExplanationWithPeriod("Keepalive ping: $withStrip")
    }
    val own = "$label request under its own cache class, separate from the main prefix"
    return cacheExplanationWithPeriod(
        if (withStrip == null) own
        else "$label request: ${withStrip.replaceFirstChar { it.lowercase() }}"
    )
}

/** Recorded provider downgrade on a main row, by strip level. */
private fun mainStripReason(row: UsageEventEntity): String? = when {
    row.downgradeLevel >= 3 ->
        "Cache routing key, cache-lifetime (retention) field and reasoning summary " +
            "were stripped by a recorded provider downgrade (strip level ${row.downgradeLevel})."
    row.downgradeLevel >= 2 ->
        "Cache routing key and cache-lifetime (retention) field were stripped " +
            "by a recorded provider downgrade (strip level ${row.downgradeLevel})."
    row.downgradeLevel >= 1 ->
        "The cache-lifetime (retention) field was stripped by a recorded " +
            "provider downgrade (strip level ${row.downgradeLevel})."
    else -> null
}

/**
 * Compaction truth comes from the recorded warm/cold component. A warm
 * summary replays the exact main prefix under main routing, so a low
 * hit there is a real prefix miss, not a separate class working as
 * designed. A cold summary states why warm replay was impossible. Any
 * underlying diff components beside the warm/cold label keep their
 * phrases after it.
 */
private fun compactionMissReason(
    row: UsageEventEntity,
    components: List<String>,
    highHit: Boolean = false,
): String {
    val downgrade = when {
        row.downgradeLevel >= 2 ->
            " Cache routing key and retention were stripped by a recorded provider downgrade."
        row.downgradeLevel >= 1 ->
            " The 24h retention field was stripped by a recorded provider downgrade."
        else -> ""
    }
    val warmCold = components.firstOrNull { it in CacheDiagnostics.COMPACTION_LABELS }
    // Zero cached is not "only the head": nothing hit, so the prefix
    // diverged at or near the start, the routing key or parameters
    // moved it to a cold backend, or the whole entry had evicted. A
    // nonzero head hit is the shared system and tools surviving.
    val served = if (row.cachedTokens <= 0) {
        "the provider served nothing from cache, so the prefix diverged at or " +
            "near the start, routing moved it to a cold backend, or the entry " +
            "had fully evicted"
    } else {
        "the provider served only the shared head"
    }
    // A high hit is the warm replay working as designed (on device a
    // 98.57 percent compaction row read like a failure): say so plainly
    // instead of narrating a miss that did not happen.
    val headline = when {
        highHit && warmCold != null && warmCold.startsWith("compactionWarm") ->
            "Warm compaction replayed the main prefix and hit " +
                "${cachePercentage(row.cachedTokens, row.inputTokens)}% cached. " +
                "That is the expected warm result, not a cache failure.$downgrade"
        highHit && warmCold != null ->
            "Compaction summarized without replaying the main prefix and hit " +
                "${cachePercentage(row.cachedTokens, row.inputTokens)}% cached " +
                "on its own prefix. That is not a main-prefix failure.$downgrade"
        warmCold == "compactionWarm" ->
            "Warm compaction replayed the exact main prefix and routed with the main " +
                "cache class, but $served. Exact prefix, only head hit: " +
                "routing/retention/keepalive must be checked before compaction. " +
                "24h retention is a hint, not a guarantee, and a queued or " +
                "overdue keepalive with 0 pings means nothing rewarmed the " +
                "history tail. Idle expiry/eviction or cold routing are the " +
                "possibilities; this row alone does not prove which.$downgrade"
        warmCold == "compactionWarmNoSnapshot" ->
            "Warm compaction replayed the main prefix and routed with the main " +
                "cache class, but $served. No persisted prefix snapshot survived " +
                "to prove the prefix was unchanged since the last request, so it " +
                "may have changed while away, or the cache may have expired or " +
                "evicted; neither is proven.$downgrade"
        warmCold == "compactionWarmPrefixChanged" ->
            "Warm compaction replayed the current main prefix, but that prefix had " +
                "already changed since the last request, so $served.$downgrade"
        warmCold == "compactionWarmIdentityChanged" ->
            "Warm compaction replayed the main prefix bytes, but the request " +
                "identity around them changed since the last main request " +
                "(routing, wire, endpoint, model, headers, strip, safety, " +
                "field order, key, or parameters), so the replay was warm " +
                "without being proven exact and $served.$downgrade"
        warmCold == "compactionColdDifferentModel" ->
            "Expected cold compaction: the summary model differs from the main model, so it " +
                "summarized from a transcript instead of replaying the main prefix.$downgrade"
        warmCold == "compactionColdNoPrefix" ->
            "Expected cold compaction: no exact main prefix was available to replay, so it " +
                "summarized from a transcript.$downgrade"
        warmCold == "compactionColdTooLarge" ->
            "Expected cold compaction: the main prefix was too large for the summary window, " +
                "so it summarized from a transcript.$downgrade"
        warmCold == "compactionColdWarmFailed" ->
            "Cold compaction: the warm summary attempt could not be used, so it fell " +
                "back to a transcript summary.$downgrade"
        warmCold == "compactionColdCompression" ->
            "Expected cold compaction compression pass over an oversized summary, separate " +
                "from the main prefix.$downgrade"
        else ->
            "Compaction request hit " +
                "${cachePercentage(row.cachedTokens, row.inputTokens)}% cached: " +
                "this row predates warm/cold recording, so whether " +
                "it replayed the main prefix is unknown" +
                (if (highHit) ".$downgrade"
                else ", and no recorded label makes this an expected " +
                    "cold summary.$downgrade")
    }
    val underlying = componentPhrases(
        // Plain "compaction" is the post-fold main-row label; on
        // this summary row its phrase ("first request after the
        // fold, expected cold rebuild") would contradict the
        // headline and excuse the miss it just named.
        components.filter { it !in CacheDiagnostics.COMPACTION_LABELS &&
            it != "none" && it != "compaction" },
        suppressStrip = row.downgradeLevel >= 1,
        highHit = highHit,
        row = row,
    )
    return if (underlying == null) headline
    else "$headline Also: ${underlying.replaceFirstChar { it.lowercase() }}."
}

/** Joined phrases for every component that earns one, or null. */
private fun componentPhrases(
    components: List<String>,
    suppressStrip: Boolean,
    highHit: Boolean = false,
    row: UsageEventEntity? = null,
): String? {
    val phrases = components.mapNotNull { componentPhrase(it, components, suppressStrip, highHit, row) }
    if (phrases.isEmpty()) return null
    return phrases.mapIndexed { index, phrase ->
        if (index == 0) phrase else phrase.replaceFirstChar { it.lowercase() }
    }.joinToString("; ")
}

/** Exact trigger and counts recorded by ContextHygiene for one eviction batch. */
private fun imageEvictionPhrase(component: String): String {
    val fields = component.removePrefix("imageEvict(").removeSuffix(")")
        .split(",")
    if (fields.size != 9) {
        return "Older images were evicted or stripped, rewriting early history"
    }
    val trigger = when (fields[0]) {
        "count" -> "provider image-count cap ${fields[1]} forced eviction"
        "bytes" -> "provider or request image-byte cap ${cacheTokenCount(fields[1].toLong())} base64 chars forced eviction"
        "relief" -> "context relief for ${fields[1]} images forced eviction"
        "budget" -> "explicit image budget ${fields[1]} forced eviction"
        "policy" -> "AH2 image-char policy cap ${cacheTokenCount(fields[1].toLong())} batched on the compaction fold"
        "heap" -> "heap-pressure image cap ${cacheTokenCount(fields[1].toLong())} base64 chars batched on the compaction fold"
        "soft" -> "soft image-retention cap ${cacheTokenCount(fields[1].toLong())} base64 chars batched on the compaction fold"
        "replay" -> "restart replay restored the persisted eviction boundary"
        else -> "image pressure forced eviction"
    }
    val fold = if (fields[8] == "1") {
        "Compaction fold was available"
    } else {
        "No compaction fold absorbed it"
    }
    return "Older images were evicted, rewriting early history: $trigger; " +
        "present images ${fields[2]}->${fields[3]}, present image chars " +
        "${cacheTokenCount(fields[4].toLong())}->${cacheTokenCount(fields[5].toLong())}, " +
        "evicted ${fields[6]}, boundary msg[${fields[7]}]; $fold"
}

private fun appendPhrase(added: String?, row: UsageEventEntity?): String {
    val suffix = added?.let { " (+$it)" }.orEmpty()
    return when {
        row != null && row.cachedTokens <= 0L ->
            "Only new messages were appended$suffix, but the whole prefix missed: " +
                "0 cached cannot be explained by the new batch or cache-block rounding"
        row != null && row.cachedTokens * 100 < row.inputTokens * 90 ->
            "Only new messages were appended$suffix, but the cached share fell short " +
                "of the prior prefix, so part of the old prefix also missed"
        else ->
            "Only new messages were appended$suffix; the uncached share is that new " +
                "output and tool results, plus cache-block rounding at the tail"
    }
}

/**
 * Tail-adjacent history divergence beside append growth at a high
 * hit, classified by the single shared predicate in
 * [CacheDiagnostics.isTailAdjacentHistory] — the same bound the
 * logger's distance/candidate fields are derived from, so the row
 * that records a mutation and the report that classifies it cannot
 * drift apart. Returns (index, previousCount, currentCount) when
 * the components prove that shape, null otherwise.
 */
private fun tailAdjacentHistory(
    components: List<String>,
    row: UsageEventEntity?,
): Triple<Int, Int, Int>? {
    if (row == null) return null
    val index = components.firstNotNullOfOrNull { component ->
        Regex("""msg\[(\d+)]\([A-Z]+\)""").matchEntire(component)
            ?.groupValues?.get(1)?.toIntOrNull()
    } ?: return null
    val counts = components.firstNotNullOfOrNull { component ->
        Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(component)
    } ?: return null
    val from = counts.groupValues[1].toInt()
    val to = counts.groupValues[2].toInt()
    if (!CacheDiagnostics.isTailAdjacentHistory(
            index, from, to, row.cachedTokens, row.inputTokens)) return null
    return Triple(index, from, to)
}

/**
 * Bounded append-growth history proof for restart classification.
 * The strict tail predicate above is distance 16 or less, but the
 * history kind already treats append growth within 32 messages of
 * the tail at a 90%+ hit as healthy, and a 98%+ hit with at most
 * 2% uncached has bounded re-bill cost at any recorded distance.
 * Device rows at 96.95% (msg[141] of 166->169, distance 25) and
 * 98.79% were healthy by those bounds yet headlined restart only
 * because restart suppression used the stricter tail bound alone.
 * System/tools/routing/strip beside it still earn their own kinds
 * through healthyAppendHistory's exclusions.
 */
private fun boundedAppendHistory(
    components: List<String>,
    row: UsageEventEntity?,
    highHit: Boolean,
): Boolean {
    if (row == null || !highHit) return false
    val msg = components.firstOrNull { it.startsWith("msg[") } ?: return false
    if (components.none { it.startsWith("msgCount(") }) return false
    return healthyAppendHistory(msg, components, row, highHit)
}

private fun boundedAppendTriple(
    components: List<String>,
    row: UsageEventEntity?,
): Triple<Int, Int, Int>? {
    if (row == null) return null
    val highHit = row.inputTokens > 0 && row.cachedTokens * 100 >= row.inputTokens * 90
    if (!boundedAppendHistory(components, row, highHit)) return null
    val index = components.firstNotNullOfOrNull { component ->
        Regex("""msg\[(\d+)]\([A-Z]+\)""").matchEntire(component)
            ?.groupValues?.get(1)?.toIntOrNull()
    } ?: return null
    val counts = components.firstNotNullOfOrNull { component ->
        Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(component)
    } ?: return null
    return Triple(index, counts.groupValues[1].toInt(), counts.groupValues[2].toInt())
}

/**
 * A msg[N](SYSTEM) change is a history system message (the fold
 * summary head, harness context, a notice), not the system prompt:
 * the prompt is the separate system component / identity field, and
 * the two can legitimately read system=same beside msg[0](SYSTEM).
 * Beside a recorded fold the summary head replacing the earlier head
 * is the fold itself; name its recorded char growth as expected at
 * the fold instead of reading as unexplained system growth.
 */
private fun msgChangePhrase(
    component: String,
    components: List<String>,
    row: UsageEventEntity?,
): String {
    val tailAdjacent = tailAdjacentHistory(components, row)
    (tailAdjacent ?: boundedAppendTriple(components, row))?.let { (index, from, to) ->
        if (component == "msg[$index](TOOL)" || component.startsWith("msg[$index]")) {
            val uncached = row?.let { it.inputTokens - it.cachedTokens }
            val arithmetic = uncached?.let {
                "; ${cacheTokenCount(it)} uncached is that suffix plus " +
                    "the appended batch, not a deep prefix rewrite"
            }.orEmpty()
            // Bounded append growth past the strict tail window
            // (msg[25] of 75->78 at 95.87%, distance 50) is healthy
            // by its bounded re-bill share, but it is not
            // tail-adjacent; naming it so misstates the distance
            // the same sentence just recorded.
            val shape = if (tailAdjacent != null) {
                "a tail-adjacent history finalization beside appended messages"
            } else {
                "a bounded append-growth history finalization beside " +
                    "appended messages"
            }
            return "History changed at $component, ${from - index} messages " +
                "from the previous tail ($from->$to): $shape, so " +
                "only the suffix from there re-billed$arithmetic"
        }
    }
    if (!component.endsWith("(SYSTEM)")) return "History changed at $component"
    if ("compaction" !in components) {
        return "History changed at $component (a history system message, " +
            "not the system prompt)"
    }
    val mutation = row?.cacheIdentity?.let {
        Regex("""msgMutation=(\d+):[a-zA-Z]+:chars(\d+)->(\d+):count\d+->\d+""")
            .find(it)
    }
    val index = component.removePrefix("msg[").substringBefore(']')
    val growth = mutation?.takeIf { it.groupValues[1] == index }?.let {
        val before = it.groupValues[2].toLong()
        val after = it.groupValues[3].toLong()
        val delta = after - before
        val signed = if (delta >= 0) "+${cacheTokenCount(delta)}"
            else "-${cacheTokenCount(-delta)}"
        "; the summary head is ${cacheTokenCount(before)}->" +
            "${cacheTokenCount(after)} chars ($signed), expected at the fold"
    }.orEmpty()
    val prompt = if (row?.cacheIdentity?.contains("system=same") == true) {
        "; the system prompt itself is unchanged (system=same)"
    } else ""
    return "The fold summary replaced the earlier history head at $component " +
        "(a history system message, not the system prompt)$growth$prompt"
}

/**
 * Wording for a frozen-system change. The old parenthetical
 * "(skills, settings, agent or worldbook)" blamed volatile inputs
 * that cannot rebuild a pinned system in-session: FrozenSystemCache
 * defers skill-catalog, worldbook-system, file-body, project-config,
 * enabled-skill, and template-version changes while pinned. A
 * recorded system change is therefore either an intentional
 * non-volatile rebuild (settings, mode/conversation, pinned
 * instructions, agent-context toggles) or a different snapshot
 * adopted when pinning did not carry over (restart, new session,
 * app update, where deferred volatile content is picked up). The
 * row records no per-input reason, so name the class the available
 * identity fields prove and say the exact input is unrecorded
 * instead of guessing one from a list.
 */
private fun systemChangePhrase(
    component: String,
    components: List<String>,
    row: UsageEventEntity?,
    counts: Pair<String?, String?> = null to null,
): String {
    val base = when {
        component.startsWith("systemCount(") ->
            "System section count changed (${counts.first}->${counts.second})"
        component == "system" -> "System prefix changed"
        else -> "System prefix changed at $component"
    }
    val identity = row?.cacheIdentity
    val versionChange = identityField(identity, "appVersion")
        ?.split("->")?.takeIf { it.size == 2 && it[0] != it[1] }
    val restart = components.any { it in CacheDiagnostics.FIRST_REQUEST_LABELS } ||
        identityField(identity, "processAgeMin") == "0"
    val qualifier = when {
        "compaction" in components ->
            ": the fold does not rebuild the frozen system, so this was an " +
                "intentional non-volatile rebuild on top of the folded-history " +
                "cold start, not volatile skill/worldbook/file churn, which is " +
                "deferred while pinned"
        versionChange != null ->
            ": app updated ${versionChange[0]}->${versionChange[1]} and a " +
                "different frozen snapshot was adopted (new prompt template " +
                "and/or deferred volatile content picked up); an intentional " +
                "rebuild, exact input not recorded"
        restart ->
            ": a different frozen snapshot was adopted after restart — either " +
                "an intentional non-volatile input changed (settings, " +
                "mode/conversation, pinned instructions, agent context) or " +
                "volatile skill/worldbook/file content deferred while the old " +
                "process was pinned was picked up; exact input not recorded"
        else ->
            ": an intentional non-volatile rebuild (settings, " +
                "mode/conversation, pinned instructions, or agent context), " +
                "not volatile skill/worldbook/file churn, which is deferred " +
                "while pinned; exact input not recorded"
    }
    return base + qualifier
}

private fun componentPhrase(
    component: String,
    components: List<String>,
    suppressStrip: Boolean,
    highHit: Boolean = false,
    row: UsageEventEntity? = null,
): String? {
    val counts = Regex("""\((\d+)->(\d+)\)""").find(component)
    val from = counts?.groupValues?.get(1)
    val to = counts?.groupValues?.get(2)
    return when {
        component == "firstRequestNewChat" ->
            "First request in a new chat, cold cache expected"
        component == "firstRequestRestart" -> when {
            // Warm restart: the cached share proves the prefix survived,
            // so no eviction or cold-routing claim.
            highHit && components.size > 1 && "none" !in components ->
                "First request since app restart"
            highHit ->
                "First request since app restart, prefix unchanged"
            // A recorded local change beside the restart explains the
            // miss on its own; do not add provider expiry beside it.
            components.any { it != component && it != "none" &&
                it != "append" && !it.startsWith("append(+") } ->
                "First request since app restart"
            row != null && coldAfterIdleCap(row) != null ->
                "First request since app restart, cold after idle with " +
                    "identity same and append-only history"
            else ->
                "First request since app restart with an append-only prefix; " +
                    "the cause is not proven by this row, and provider-side " +
                    "expiry, eviction, or cold routing are possibilities only " +
                    "if the identity proof is all same"
        }
        component == "firstRequestProviderSwitch" ->
            if (highHit) {
                "Provider, protocol or model changed since the last request"
            } else {
                "Provider, protocol or model changed since the last request, cold cache expected"
            }
        component == "firstRequestPrefixChanged" -> when {
            // Proven bounded tail mechanics at a high hit: the restart
            // plainly did not cold-miss, say the prefix survived.
            highHit && (tailAdjacentHistory(components, row) != null ||
                boundedAppendHistory(components, row, highHit)) ->
                "First request since app restart; the cached prefix survived " +
                    "the restart, only the recent tail re-billed"
            components.size > 1 -> "First request since app restart"
            else -> "First request since app restart and the prefix changed while away"
        }
        component == "firstRequestNoSnapshot" || component == "firstRequest" ->
            "First request since app restart or snapshot reset; no snapshot " +
                "proves the prefix unchanged, so the cause is unknown"
        component == "system" || component.startsWith("system[") ->
            systemChangePhrase(component, components, row)
        component.startsWith("systemCount(") ->
            systemChangePhrase(component, components, row, from to to)
        component == "tools" ->
            "Tool set changed (plugins, MCP or deferred tools)"
        component.startsWith("tools[") ->
            "Tool set changed at $component (plugins, MCP or deferred tools)"
        component == "toolsAppend" ->
            "Tools were appended to the tool list, which sits before the history, so cached history after it was discarded"
        component.startsWith("toolsAppend(") ->
            "Tools were appended to the tool list ($from->$to), which sits before the history, so cached history after it was discarded"
        component == "compaction" ->
            "History was compacted into a summary, so this first request after " +
                "the fold is the expected cold rebuild of the folded prefix: " +
                "an unavoidable cold start, not a cache failure"
        component == "shrink" ->
            "Older tool results were shrunk in a stepped hygiene batch, rewriting early history"
        component == "imageEvicted" ->
            "Older images were evicted or stripped, rewriting early history"
        component.startsWith("imageEvict(") -> imageEvictionPhrase(component)
        component == "msgCount" ->
            if ("compaction" in components) "History got shorter at the fold"
            else "History got shorter (compaction, shrink or edit)"
        component.startsWith("msgCount(") -> when {
            from != null && to != null && to.toInt() < from.toInt() &&
                "compaction" in components ->
                "History got shorter at the fold ($from->$to)"
            from != null && to != null && to.toInt() < from.toInt() ->
                "History got shorter ($from->$to; compaction, shrink or edit)"
            from != null && to != null && to.toInt() > from.toInt() ->
                if (tailAdjacentHistory(components, row) != null ||
                    boundedAppendHistory(components, row, highHit)) null
                else "History message count changed ($from->$to)"
            else -> null
        }
        component == "none" -> when {
            // A wrapper already states the stable prefix.
            components.any { it in CacheDiagnostics.FIRST_REQUEST_LABELS } -> null
            row != null && row.cachedTokens <= 0L ->
                "Prefix identical, but the whole prefix missed: 0 cached cannot be explained by the new tail or cache-block rounding"
            row != null && row.cachedTokens * 100 < row.inputTokens * 90 ->
                "Prefix identical, but the cached share fell short of the prior prefix, so part of the old prefix also missed"
            else ->
                "Prefix identical; the uncached share is the new tail and provider cache-block rounding, not a history rewrite"
        }
        component == "append" -> appendPhrase(null, row)
        component.startsWith("append(+") -> {
            val added = component.removePrefix("append(+").removeSuffix(")")
            appendPhrase(added, row)
        }
        component.contains("(tail)") -> when {
            row != null && row.cachedTokens <= 0L ->
                "Only the new tail changed, but the whole prefix missed: 0 cached cannot be explained by the tail or cache-block rounding"
            row != null && row.cachedTokens * 100 < row.inputTokens * 90 ->
                "Only the new tail changed, but part of the prior prefix also missed"
            else ->
                "Only the new tail changed; the uncached share is the new tail and cache-block rounding"
        }
        component.startsWith("msg[") -> msgChangePhrase(component, components, row)
        component == "params" ->
            // Routing/retention are the key/strip components, named by
            // their own phrases; listing them here double-reported the
            // same cause when params and key changed together.
            "Request parameters changed since the previous request (thinking, " +
                "temperature, output limit or summary)"
        component == "key" ->
            "Cache routing key changed since the previous request, so it may have " +
                "routed to a backend without the warm prefix" +
                if ("compaction" in components)
                    ", an avoidable routing change on top of the folded-history cold start"
                else ""
        component == "strip" ->
            if (suppressStrip) null
            else "Cache-field strip level changed since the previous request, so " +
                "cache routing fields were added or removed"
        component == "routing" ->
            "Cache routing identity changed since the previous request, so it may " +
                "have routed to a backend without the warm prefix"
        component == "wire" -> "Wire protocol changed since the previous request"
        component == "endpoint" -> "Endpoint changed since the previous request"
        component == "model" -> "Model changed since the previous request"
        component == "headers" -> "Request headers changed since the previous request"
        component == "headersOrder" ->
            "Request header order changed since the previous request"
        component == "safety" ->
            "Safety identity changed since the previous request"
        component == "fieldOrder" ->
            "Serialized field order changed since the previous request"
        component == "keyIdentity" ->
            "Account key identity changed since the previous request, so it may " +
                "have routed to a different cache scope"
        component == "metadataUserId" ->
            "Metadata user identity changed since the previous request"
        component == "history" -> "History changed since the previous request"
        component == "aggregate" ->
            "Request identity aggregate changed since the previous request"
        else -> null
    }
}

internal fun validCacheUsage(row: UsageEventEntity): Boolean = row.cacheReported &&
    row.inputTokens > 0 && row.cachedTokens in 0..row.inputTokens &&
    row.cacheWriteTokens in 0..(row.inputTokens - row.cachedTokens)

/** Session hit-rate totals derived from usage_events, reported rows only. */
internal data class ReportedCacheTotals(val input: Long, val cached: Long, val cacheWrite: Long = 0)

/**
 * Unreported/invalid rows are unknown, never 0-cached misses: counting
 * their input in the denominator understated the session hit rate.
 * Null when there are no events at all (legacy session, no evidence —
 * caller falls back to session totals); non-null zero totals when
 * events exist but none reported valid cache usage (rate unknown).
 */
internal fun reportedCacheTotals(events: List<UsageEventEntity>): ReportedCacheTotals? {
    if (events.isEmpty()) return null
    val valid = events.filter(::validCacheUsage)
    return ReportedCacheTotals(valid.sumOf { it.inputTokens }, valid.sumOf { it.cachedTokens },
        valid.sumOf { it.cacheWriteTokens })
}

/** Per-request denominator detail. Null when usage was not reported or is invalid. */
internal data class CacheRequestDetail(
    val totalInput: Long,
    val cached: Long,
    val notCached: Long,
    val uncached: Long,
    val cacheWrite: Long,
    val appendedMessages: Int?,
) {
    val percentLabel: String get() = if (cached == 0L) "0%" else cachePercentage(cached, totalInput) + "%"
}

internal fun cacheRequestDetail(row: UsageEventEntity): CacheRequestDetail? {
    if (!validCacheUsage(row)) return null
    val appended = CacheDiagnostics.firstDiffComponents(row.firstDiff)
        .firstNotNullOfOrNull { component ->
            Regex("""append\(\+(\d+)\)""").matchEntire(component)?.groupValues?.get(1)?.toIntOrNull()
        }
    val notCached = row.inputTokens - row.cachedTokens
    return CacheRequestDetail(
        totalInput = row.inputTokens,
        cached = row.cachedTokens,
        notCached = notCached,
        uncached = notCached - row.cacheWriteTokens,
        cacheWrite = row.cacheWriteTokens,
        appendedMessages = appended,
    )
}

internal fun cacheTokenCount(value: Long): String = String.format(Locale.US, "%,d", value)

/**
 * Full per-request numbers, shown beside the existing explanation, never
 * instead of it. Providers do not report appended-batch tokens separately,
 * so on an append-only row the uncached count is named as the new-batch
 * proxy, with its rounding and tail caveat, not as a measured batch size.
 */
internal fun cacheRequestDetailLine(row: UsageEventEntity): String? {
    val d = cacheRequestDetail(row) ?: return null
    val base = "${cacheTokenCount(d.cached)} of ${cacheTokenCount(d.totalInput)} input tokens " +
        "cached (${d.percentLabel} this request) · ${cacheTokenCount(d.notCached)} not cached: " +
        "${cacheTokenCount(d.uncached)} uncached, ${cacheTokenCount(d.cacheWrite)} cache write"
    val appended = d.appendedMessages ?: return base
    return when {
        d.cached <= 0L -> base + " · appended +$appended messages; whole prefix missed, " +
            "so the uncached count is not a new-batch proxy"
        d.cached * 100 < d.totalInput * 90 -> base + " · appended +$appended messages; " +
            "appended tokens are not reported separately, and part of the prior prefix missed"
        else -> base + " · appended +$appended messages; appended tokens are not reported " +
            "separately, so the uncached count is the new-batch proxy (new output and " +
            "tool results, plus cache-block rounding at the tail)"
    }
}


/**
 * Problem classification is event-based, never percent-based: a healthy
 * append-only request stays compact even at 89 percent when the uncached
 * share is the newly appended batch (on device, append +2 at 89.33
 * percent with a large tool result, beside append rows at 96.96 and
 * 98.2 percent). Full explanations are reserved for rows where cache
 * actually went wrong: a prefix/history mutation, system/tools/params/
 * routing-key change, unexpected cold, a cached-token drop versus the
 * previous main request beyond cache-block rounding, eviction or
 * hygiene shrink, a warm compaction replay that misses, a recorded
 * strip/downgrade, a retry or
 * fallback attempt, or unreported/invalid usage. A first request in a
 * new chat is expected cold and stays compact.
 *
 * A restart or provider switch alone is not a problem when the row is
 * warm: cached tokens are present, they have not dropped versus the
 * previous main request beyond cache-block rounding (the larger of
 * 2,048 tokens or 1 percent of the previous cached count), and either
 * the hit is high (at least 90 percent, the only signal on a first row
 * with no previous main request in the turn) or cached tokens track a
 * previous main prefix that was itself a high hit, so a large appended
 * batch lowering the percent does not fake a miss. On device a restart
 * append at 98.87 percent (394,484 of 399,008 cached, appended +4) was
 * flagged "restart/provider switch" with an idle-eviction explanation
 * even though the prefix plainly stayed warm. A cold or low restart, a
 * drop beyond the allowance, and any mutation, system/tools/params/
 * routing-key change, a missing warm compaction, eviction, strip, retry, or
 * unreported usage beside the restart stay problems with full detail;
 * only the restart kind itself drops out on a warm row. A prefix that
 * changed while away, and a restart with no snapshot to prove the
 * prefix unchanged, keep the restart kind. Returns stable kind ids,
 * empty for a healthy row.
 */
/**
 * True when [component] is the history change a recorded compaction
 * fold itself makes: the summary head system message, or the message
 * count shrinking. Anything else beside a fold (a user/tool message
 * rewrite, a growing count) is not explained by the fold.
 */
private fun foldExplainsHistory(component: String, components: List<String>): Boolean {
    if ("compaction" !in components) return false
    return when {
        component.startsWith("msg[") -> component.endsWith("(SYSTEM)")
        component == "msgCount" -> true
        component.startsWith("msgCount(") -> {
            val counts = Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(component)
            counts != null &&
                counts.groupValues[2].toInt() < counts.groupValues[1].toInt()
        }
        else -> false
    }
}

/**
 * Provider/model with no prompt-cache support: zero cached, no cache
 * read/write price recorded, and not a Meta model (Meta stays strict).
 * Expected cold, never a problem or a miss.
 */
internal fun hasNoCacheSupport(row: UsageEventEntity): Boolean =
    row.cachedTokens <= 0 && row.cacheWriteTokens <= 0 &&
        row.cacheReadPrice == null && row.cacheWritePrice == null &&
        !row.model.startsWith("muse-", ignoreCase = true) &&
        !row.providerName.contains("meta", ignoreCase = true) &&
        (row.model.contains("nemotron", ignoreCase = true) ||
            row.providerName.contains("nvidia", ignoreCase = true))

/**
 * Normal append/tool history at a 90%+ hit is healthy, however deep
 * the finalized message sits: on device msg[223] with count 238->241
 * at 97.72% headlined as a problem. Only a low hit, a shrinking
 * count, an early divergence, or a system/tools/routing change
 * beside it makes history a problem.
 */
private fun healthyAppendHistory(
    component: String,
    components: List<String>,
    row: UsageEventEntity,
    highHit: Boolean,
): Boolean {
    if (!highHit) return false
    if (components.any { it == "system" || it.startsWith("system[") ||
            it.startsWith("systemCount(") || it == "tools" ||
            it.startsWith("tools[") || it == "params" || it == "key" ||
            it == "strip" }) return false
    val counts = components.firstNotNullOfOrNull {
        Regex("""msgCount\((\d+)->(\d+)\)""").matchEntire(it)
    } ?: return component.startsWith("msgCount")
    val from = counts.groupValues[1].toInt()
    val to = counts.groupValues[2].toInt()
    if (to <= from) return false
    val index = components.firstNotNullOfOrNull {
        Regex("""msg\[(\d+)]\([A-Z]+\)""").matchEntire(it)
            ?.groupValues?.get(1)?.toIntOrNull()
    } ?: return true
    val uncached = row.inputTokens - row.cachedTokens
    // Early divergence rewrites most of the prefix even at a high
    // hit on a short request; deep history finalization does not.
    // Beyond 32 messages, a 98%+ hit with at most 2% uncached is
    // still bounded re-bill cost (98.79% device row), not a deep
    // prefix rewrite worth headlining as a problem. That bounded
    // share is the proof at any recorded distance or index: an
    // early index at 98.79% re-billed only 1.21% of input, so the
    // index floor below must not resurrect it as a problem, while
    // an early index at a merely high hit (97.72%) still flags.
    if (row.cachedTokens * 100 >= row.inputTokens * 98 &&
        uncached * 50 <= row.inputTokens) return true
    if (index < 16) return false
    if (from - index <= 32) return true
    // 95.87% history append device row: bounded 4.13% re-bill at a
    // high hit with growing count is healthy append mechanics, not
    // a headline problem. Low hit / shrinking / system still flag.
    return row.cachedTokens * 100 >= row.inputTokens * 95 &&
        uncached * 20 <= row.inputTokens
}

internal fun cacheProblemKinds(
    row: UsageEventEntity,
    previousMainCached: Long? = null,
    previousMainInput: Long? = null,
): List<String> {
    if (hasNoCacheSupport(row)) return emptyList()
    if (!validCacheUsage(row)) return listOf("unreported")
    val kinds = linkedSetOf<String>()
    val components = CacheDiagnostics.firstDiffComponents(row.firstDiff)
    // Upgrade + long-idle cold return is one expected event when
    // the only recorded components are the restart/append and
    // the upgrade's own routing/params change; counting restart
    // + routing + cold triple-counts it. Any other component
    // (system/tools/history/strip) still earns its own kind below.
    // One bounded exception (Dec 25: cold 0% after update, 535
    // idle minutes, keepalive exactPrefixUnavailable, restart
    // divergence at msg[99]): a tail-bounded history divergence
    // beside append growth, with system/tools/routing recorded
    // unchanged, is the same unpinged-gap event, not a separate
    // restart+history problem masking it; 0 cached on the
    // unchanged head is what the upgrade kind names. Deep or
    // shrinking divergence, and any system/tools/routing change,
    // still earn their own kinds below.
    val boundedUpgradeHistory =
        exactPrefixUnavailableStop(row.cacheIdentity) &&
            prefixIdentityUnchanged(row.cacheIdentity) &&
            boundedRestartHistory(components)
    if (upgradeReturn(row) != null && components.all { component ->
            component == "none" || component == "append" ||
                component.startsWith("append(+") ||
                component.contains("(tail)") ||
                component == "key" || component == "params" ||
                component in CacheDiagnostics.FIRST_REQUEST_LABELS ||
                (boundedUpgradeHistory &&
                    (component.startsWith("msg[") ||
                        component.startsWith("msgCount(")))
        }) return listOf(
            // A recorded keepalive HTTP 400 failure is the named
            // cause, not a benign expected-once upgrade return,
            // when identity is proven unchanged and append-only.
            if (keepaliveHttp400Stop(row.cacheIdentity) != null &&
                prefixIdentityUnchanged(row.cacheIdentity) &&
                identityField(row.cacheIdentity, "divergenceClass") ==
                    "appendOnly") "keepalive400" else "upgradeReturn")
    val highHit = row.cachedTokens * 100 >= row.inputTokens * 90
    // Compaction is not a failure by itself. A warm replay that hits, a
    // by-design cold summary (different model, no prefix, too large,
    // compression pass), and the first main request after a fold (the
    // expected cold rebuild) are all working as designed; only a warm
    // replay that misses, a warm-failed fallback, or an unlabeled
    // legacy compaction row that misses is a problem. Other problem
    // components beside an expected compaction still add their kinds.
    // The plain "compaction" component labels the first main
    // request after a fold, whose cold rebuild is expected. On a
    // compaction-class row that same plain label is not a warm/cold
    // truth label at all: a low summary row carrying only it (4%
    // of 814k, or 34.23% beside shrink) escaped every kind, cold
    // included, because the post-fold exemption swallowed the
    // summary miss itself. Only non-compaction rows get it.
    val expectedCompaction = highHit ||
        ("compaction" in components && row.cacheClass != "compaction") ||
        components.any { it in setOf(
            "compactionColdDifferentModel", "compactionColdNoPrefix",
            "compactionColdTooLarge", "compactionColdCompression") }
    if (row.cacheClass == "compaction" && !expectedCompaction) kinds += "compaction"
    if (row.downgradeLevel >= 1) kinds += "strip"
    if (row.attemptKind == "retry" || row.attemptKind == "fallback") kinds += "retry"
    // Append-only cached tokens should not fall versus the previous main
    // request; allow cache-block rounding at the tail (the larger of
    // 2,048 tokens or 1 percent of the previous cached count) before
    // calling it a drop. A drop already explained by a recorded local
    // change (fold, system/tools/history rewrite, routing or provider
    // switch, strip) is not a second, provider-blaming problem: the
    // recorded change is the explanation.
    val explainedDrop = row.downgradeLevel >= 1 || components.any { component ->
        component == "compaction" || component in CacheDiagnostics.COMPACTION_LABELS ||
            component == "shrink" || component == "imageEvicted" ||
            component.startsWith("imageEvict(") ||
            component == "system" || component.startsWith("system[") ||
            component.startsWith("systemCount(") ||
            component == "tools" || component.startsWith("tools[") ||
            component == "toolsAppend" || component.startsWith("toolsAppend(") ||
            component == "params" || component == "key" || component == "strip" ||
            component in setOf("routing", "wire", "endpoint", "model", "headers",
                "headersOrder", "safety", "fieldOrder", "keyIdentity",
                "metadataUserId", "aggregate", "history") ||
            component.startsWith("msg[") || component == "msgCount" ||
            component.startsWith("msgCount(") ||
            component == "firstRequestProviderSwitch" ||
            component == "firstRequestPrefixChanged" ||
            component == "firstRequestNewChat"
    }
    // 97.39% restart append was labeled problem only because cached
    // tokens fell versus a larger previous request. A high hit is
    // healthy; problem requires a low hit or a deep divergence kind
    // (system/tools/history/routing), which still fires separately.
    val drop = !highHit && !explainedDrop && previousMainCached != null && isMainCacheRow(row) &&
        row.cachedTokens < previousMainCached - maxOf(2048L, previousMainCached / 100)
    // Tracking counts only when the previous main prefix was itself
    // warm; tracking a cold previous row is still a low hit. A caller
    // that supplies no previous input gets tracking on cached alone.
    val tracksPrevious = previousMainCached != null && isMainCacheRow(row) && !drop &&
        row.cachedTokens > 0 &&
        (previousMainInput == null || previousMainInput <= 0 ||
            previousMainCached * 100 >= previousMainInput * 90)
    val warmRestart = row.cachedTokens > 0 && !drop && (highHit || tracksPrevious)
    for (component in components) {
        when {
            component == "none" || component == "append" ||
                component.startsWith("append(+") || component.contains("(tail)") ||
                component == "firstRequestNewChat" -> Unit
            component in CacheDiagnostics.COMPACTION_LABELS || component == "compaction" -> {
                if (!expectedCompaction) kinds += "compaction"
            }
            component == "shrink" || component == "imageEvicted" ||
                component.startsWith("imageEvict(") -> kinds += "eviction"
            component == "system" || component.startsWith("system[") ||
                component.startsWith("systemCount(") -> kinds += "system"
            component == "tools" || component.startsWith("tools[") ||
                component == "toolsAppend" || component.startsWith("toolsAppend(") ->
                kinds += "tools"
            component == "params" || component == "key" ||
                component in setOf("routing", "wire", "endpoint", "model",
                    "headers", "headersOrder", "safety", "fieldOrder",
                    "keyIdentity", "metadataUserId", "aggregate") ->
                kinds += "routing"
            component == "strip" -> kinds += "strip"
            // Warm restart or provider switch: not a problem by itself.
            // Any other problem component beside it still adds its kind.
            // A prefix-changed restart label whose only recorded
            // divergence is proven tail-adjacent mechanics at a high
            // hit is the same warm restart (on device msg[341](TOOL)
            // of 350->354 at 98.6% headlined restart/provider switch
            // even though the prefix plainly survived); a deep or
            // material change beside it still adds its own kind, and
            // prefix-changed/no-snapshot without that proof keep the
            // restart kind.
            warmRestart && (component == "firstRequestRestart" ||
                component == "firstRequestProviderSwitch" ||
                (component == "firstRequestPrefixChanged" &&
                    (tailAdjacentHistory(components, row) != null ||
                        boundedAppendHistory(components, row, highHit)))) -> Unit
            // A fold recorded beside a restart label is the recorded
            // local change; the restart kind would double-count it
            // and invite restart/expiry blame for the cold rebuild.
            component in CacheDiagnostics.FIRST_REQUEST_LABELS ->
                if ("compaction" !in components) {
                    // Proven same identity, append-only, keepalive
                    // stopped on a named cap during the idle gap:
                    // headline the cold-after-idle event, not the
                    // restart that merely revealed it. Provider
                    // switch, prefix-changed, and no-snapshot rows
                    // keep the restart kind: identity is not proven
                    // same there.
                    kinds += if (component == "firstRequestRestart" &&
                        coldAfterIdleCap(row) != null) "coldAfterIdle" else "restart"
                }
            // Fold-shaped history change beside a recorded compaction
            // is the fold itself, not a second problem: the summary
            // head (msg[N](SYSTEM)) replacing the earlier head and
            // the message count shrinking are exactly what a fold
            // does, and the detail text already calls the rebuild
            // expected. Counting "history" beside it made the
            // headline flag an expected rebuild as a problem (Dec 23
            // device row: compaction+msg[0](SYSTEM)+msgCount(694->297)
            // at 3.76%). A non-system message change, or a count that
            // grows, beside a fold is not fold-shaped and still flags;
            // a history change with no fold recorded always flags.
            component.startsWith("msg[") || component == "msgCount" ||
                component.startsWith("msgCount(") ->
                // Fold-shaped beside a compaction, and tail-adjacent
                // beside append growth at a high hit, are expected
                // mechanics with bounded suffix cost, not headline
                // problems; the row detail still names them. Deep,
                // shrinking, or low-hit history changes still flag.
                if (!foldExplainsHistory(component, components) &&
                    tailAdjacentHistory(components, row) == null &&
                    !healthyAppendHistory(component, components, row, highHit)) kinds += "history"
            // Unknown component: name it as unknown, never invent a
            // history change. responsesDedupe is a known no-op repair.
            component.startsWith("responsesDedupe") -> Unit
            else -> kinds += "unknown"
        }
    }
    // Auxiliary classes run under their own prefix, so a cold aux row
    // (vision, subagent) is expected; cold is a problem on main rows
    // and on compaction, which replays the main prefix when warm.
    // Keepalive replays the main prefix too, so a cold keepalive is
    // a problem, not a healthy aux row. But when the compaction kind
    // already fired, it encodes the miss itself (warm replay missed
    // / warm-failed fallback), so a zero cached count is the same
    // event, not a second cold problem — unlike restart, which alone
    // is not a miss and needs cold beside it to name the failure.
    // The row detail still shows 0 cached. The expected-compaction
    // suppression covers main/compaction rows only: a keepalive
    // after a fold replays a prefix already sent once, so its cold
    // result stays a problem even beside a compaction component.
    // Stable-prefix shortfall: the recorded diff proves the prefix did
    // not change ("none" or a tail-only change, no append batch to
    // explain the uncached share), yet under 90% hit. Part of the prior
    // prefix missed with no recorded local cause; without this kind the
    // row read healthy and the miss was unattributed. Append rows are
    // exempt: their uncached share is the new batch by design, and a
    // real shortfall there is caught by the drop check above.
    val stablePrefix = components.isNotEmpty() && components.all { component ->
        component == "none" || component.contains("(tail)") ||
            component in CacheDiagnostics.FIRST_REQUEST_LABELS
    }
    if (stablePrefix && !highHit && row.cachedTokens > 0 &&
        "firstRequestNewChat" !in components &&
        (isMainCacheRow(row) || row.cacheClass == "keepalive")) kinds += "shortfall"
    // No recorded diff at all on a low main row (legacy row or missing
    // diagnostics): the miss exists and its cause is unknown. Naming it
    // unknown beats reading healthy; aux classes stay exempt because a
    // low hit under their own prefix is expected.
    if (components.isEmpty() && !highHit && row.cachedTokens > 0 &&
        isMainCacheRow(row)) kinds += "unknown"
    if (row.cachedTokens <= 0 && "firstRequestNewChat" !in components &&
        (row.cacheClass == "keepalive" ||
            (!expectedCompaction && "compaction" !in kinds &&
                (isMainCacheRow(row) || row.cacheClass == "compaction")))) kinds += "cold"
    if (drop) kinds += "drop"
    // A component the allowlist does not recognize was dropped by
    // firstDiffComponents; name it unknown rather than letting the
    // row read healthy or inventing a history change for it.
    if (CacheDiagnostics.firstDiffHasUnknown(row.firstDiff)) kinds += "unknown"
    // One cause, one line: a recorded cause (system/tools/history/
    // eviction/routing/strip/compaction change) already explains the
    // miss, so the cold result and the plain restart that merely
    // revealed it are the same event, not second and third problems.
    // On device one routing-key change after an app update headlined
    // "restart/provider switch, params/routing-key change, cold
    // cache" — three labels for one cause. Restart+cold stay when no
    // cause is recorded (the restart context and cold result are then
    // the only facts), and provider-switch/prefix-changed/no-snapshot
    // keep the restart kind because identity is not proven same there.
    val causeKinds = setOf(
        "system", "tools", "history", "eviction", "routing", "strip",
        "compaction")
    if (kinds.any { it in causeKinds }) {
        kinds.remove("cold")
        if ("firstRequestRestart" in components &&
            components.none { it in CacheDiagnostics.FIRST_REQUEST_LABELS &&
                it != "firstRequestRestart" }) {
            kinds.remove("restart")
        }
    }
    // One adoption event, one label: system+tools+history+routing
    // changing together is a single frozen-snapshot adoption (the
    // new snapshot carries its own system sections, tool set,
    // history head, and routing key), not four independent
    // problems plus the restart that revealed it and the cold
    // result. On device this headlined six labels for one event.
    // Independent kinds beside it (strip, retry, eviction,
    // compaction, unknown, drop) are not part of the adoption and
    // keep their own labels; the row detail still names every
    // component. Partial combinations stay itemized: three of the
    // four can still be genuinely separate changes.
    val adoptionKinds = setOf("system", "tools", "history", "routing")
    if (kinds.containsAll(adoptionKinds)) {
        val subsumed = adoptionKinds + setOf("restart", "cold")
        return listOf("adoption") + kinds.filter { it !in subsumed }
    }
    return kinds.toList()
}

private val CACHE_PROBLEM_LABELS = mapOf(
    "unreported" to "unreported usage",
    "compaction" to "compaction",
    "strip" to "strip/downgrade",
    "retry" to "retry/fallback",
    "eviction" to "eviction/hygiene shrink",
    "system" to "system change",
    "tools" to "tools change",
    "routing" to "params/routing-key change",
    "restart" to "restart/provider switch",
    "coldAfterIdle" to "cold after idle",
    "upgradeReturn" to "cold after update + long idle (expected once)",
    "keepalive400" to "cold after keepalive ping HTTP 400 (not retried)",
    "adoption" to "prefix adoption (system+tools+history+routing)",
    "history" to "history change",
    "cold" to "cold cache",
    "shortfall" to "stable-prefix shortfall",
    "drop" to "cached-token drop",
    "unknown" to "unknown prefix change",
)

/** Problem kinds per row, tracking the previous valid main request. */
internal fun cacheProblemKindsByRow(rows: List<UsageEventEntity>): List<List<String>> {
    var previousMainCached: Long? = null
    var previousMainInput: Long? = null
    return rows.map { row ->
        val kinds = cacheProblemKinds(row, previousMainCached, previousMainInput)
        if (isMainCacheRow(row) && validCacheUsage(row)) {
            previousMainCached = row.cachedTokens
            previousMainInput = row.inputTokens
        }
        kinds
    }
}

/** One summary line naming problem count and kinds, null when healthy. */
internal fun cacheProblemSummary(rows: List<UsageEventEntity>): String? {
    val byRow = cacheProblemKindsByRow(rows)
    val problemRows = byRow.count { it.isNotEmpty() }
    if (problemRows == 0) return null
    val kinds = byRow.flatten().distinct()
        .map { CACHE_PROBLEM_LABELS[it] ?: it }
    return "Cache problems on $problemRows of ${rows.size} requests: " +
        kinds.joinToString(", ") + ". Full detail on those rows only."
}


/**
 * Model names are user-configured free text, unlike the allowlisted
 * diagnostics beside them. Bound them at the export boundary: one
 * line, no control characters, capped length, so a pasted endpoint
 * URL or key in a model field cannot ride along in a shared export.
 */
internal fun exportModelName(raw: String): String =
    raw.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        .split(Regex("\\s+"))
        .filter { token ->
            token.isNotEmpty() && token.length <= 48 &&
                "://" !in token && '=' !in token && '?' !in token &&
                !token.contains("sk-", ignoreCase = true)
        }
        .joinToString(" ").take(80).trim()

/**
 * Row as the export may see it. Identity and firstDiff are sanitized
 * at insert, but the export is the boundary where diagnostics leave
 * the app (clipboard, share sheet), so re-derive both from their
 * allowlists here: a legacy or hand-edited row cannot smuggle free
 * text (prompt fragments, URLs, session ids, keys) into a share.
 */
private fun exportSafeRow(row: UsageEventEntity): UsageEventEntity = row.copy(
    model = exportModelName(row.model),
    firstDiff = CacheDiagnostics.sanitizeFirstDiff(row.firstDiff),
    cacheIdentity = CacheDiagnostics.sanitizeIdentityDetail(row.cacheIdentity),
    protocol = row.protocol?.takeIf { it in CacheDiagnostics.PROTOCOLS },
    cacheClass = row.cacheClass?.takeIf { it in CacheDiagnostics.CACHE_CLASSES },
    attemptKind = row.attemptKind?.takeIf { it in CacheDiagnostics.ATTEMPT_KINDS },
)

/**
 * Plain text for one-tap copy of every problem request, in recorded
 * order, with the same full detail and explanation the problem rows
 * show, plus the panel facts a reader needs to interpret them
 * without the app: pending tool schemas, headline scope, and each
 * row's recorded class/protocol/attempt/downgrade/output and exact
 * firstDiff components. Healthy rows are omitted entirely. Null
 * when there are no problem requests, so the copy action can stay
 * disabled with a clear empty state instead of copying a header
 * with nothing under it. Diagnostics only: counts, classes, kinds,
 * and explanations, never prompt or message contents; every
 * free-text field passes [exportSafeRow] first.
 */
internal fun problemCacheCopyText(
    rows: List<UsageEventEntity>,
    costLabel: String? = null,
    savingsLabel: String? = null,
): String? {
    val kindsByRow = cacheProblemKindsByRow(rows)
    val problems = rows.indices.filter { kindsByRow[it].isNotEmpty() }
    if (problems.isEmpty()) return null
    val summary = cacheUsageSummary(rows)
    // Models of the problem rows only: naming a healthy row's model
    // in the header misattributes the problems below it.
    val models = problems.map { exportModelName(rows[it].model) }
        .filter { it.isNotBlank() }.distinct()
    return buildString {
        appendLine("AH2 problem cache requests")
        appendLine(
            "Headline: ${summary.label} \u00b7 ${cacheTokenCount(summary.cached)} of " +
                "${cacheTokenCount(summary.input)} headline input tokens cached \u00b7 " +
                "headline requests: ${summary.countsLabel} \u00b7 " +
                "problems on ${problems.size} of ${rows.size} requests. Healthy requests omitted.")
        if (models.isNotEmpty()) appendLine("Model: ${models.joinToString(", ")}")
        costLabel?.takeIf { it.isNotBlank() }?.let { appendLine("Input cost this turn: $it") }
        savingsLabel?.takeIf { it.isNotBlank() }?.let { appendLine("Cache savings this turn: $it") }
        // Compaction cost/hit are their own line, never folded
        // into the main headline above.
        compactionCacheSummary(rows)?.let { compaction ->
            appendLine(
                "Compaction (separate from main headline): ${compaction.label} · " +
                    "${cacheTokenCount(compaction.cached)} of " +
                    "${cacheTokenCount(compaction.input)} compaction input tokens cached · " +
                    "compaction requests: ${compaction.countsLabel}")
        }
        // Panel facts the export used to drop: schemas held for the
        // next fold explain a later tools change, and the headline
        // scope note keeps aux rows from looking like headline rows.
        pendingToolSchemaFold(rows.map(::exportSafeRow))?.let { pending ->
            appendLine(
                "Pending tool schemas: ${pending.count} frozen out of this chat; " +
                    "new chats use current schemas (${pending.namesLabel()})")
        }
        if (rows.any { !isMainCacheRow(it) } && rows.any(::isMainCacheRow)) appendLine(
            "Headline rate and cost cover main requests only. Compaction " +
                "cost and hit rate are reported separately above; subagent, " +
                "vision and other auxiliary requests are labeled below and " +
                "counted in cost, not in the headline hit rate.")
        appendLine(
            "Diagnostics only: counts, classes and allowlisted identity " +
                "fields; no prompt or message contents.")
        for (index in problems) {
            val row = exportSafeRow(rows[index])
            val kinds = kindsByRow[index]
            appendLine()
            append("Request ${index + 1}")
            cacheClassLabel(row)?.let { append(" \u00b7 $it") }
            appendLine()
            appendLine("Problems: " + kinds.joinToString(", ") { CACHE_PROBLEM_LABELS[it] ?: it })
            // Recorded facts, allowlisted or numeric only. The exact
            // firstDiff components are the evidence the explanation
            // paraphrases; without them a shared export cannot be
            // checked against the classifier.
            val facts = buildList {
                if (models.size > 1 && row.model.isNotBlank()) add("model ${row.model}")
                row.cacheClass?.let { add("class $it") }
                row.protocol?.let { add("protocol $it") }
                row.attemptKind?.let { add("attempt $it") }
                if (row.downgradeLevel > 0) add("downgrade level ${row.downgradeLevel}")
                add("output ${cacheTokenCount(row.outputTokens)} tokens")
                CacheDiagnostics.firstDiffComponents(row.firstDiff)
                    .takeIf { it.isNotEmpty() }
                    ?.let { add("firstDiff ${it.joinToString("+")}") }
            }
            appendLine("Recorded: " + facts.joinToString(" \u00b7 "))
            appendLine(cacheRequestDetailLine(row)
                ?: "Cache usage was not reported or was invalid for this request.")
            cacheMissReason(row, force = true)?.let { appendLine(it) }
            if ("drop" in kinds) appendLine(
                "Cached tokens fell versus the previous main request by more than " +
                    "cache-block rounding allows and no recorded local change explains. " +
                    "Provider expiry, eviction, or cold routing are possibilities, " +
                    "not a proven cause.")
            if ("unreported" in kinds) appendLine(
                "Cache usage was not reported or was invalid for this request, so " +
                    "no hit rate is shown instead of fake zeros.")
        }
    }.trimEnd()
}

/**
 * One-tap export payload shared by Copy and Share so both actions
 * send byte-identical problem-request text. Null when healthy, so
 * both actions stay disabled instead of exporting an empty header.
 * Both go through helpers with the same size rule: past the
 * clipboard/intent cap the full text travels as a shared .txt file
 * rather than truncating diagnostics silently (Copy used to write
 * the clipboard directly and could lose an oversized export with
 * no sign anything was missing).
 */
internal fun problemCacheExportText(
    rows: List<UsageEventEntity>,
    costLabel: String? = null,
    savingsLabel: String? = null,
): String? = problemCacheCopyText(rows, costLabel, savingsLabel)

/**
 * Compact healthy-row numbers: denominator, percent, uncached/write
 * split and appended count in one line, no explanation paragraph.
 */
internal fun cacheRequestCompactLine(row: UsageEventEntity): String? {
    val d = cacheRequestDetail(row) ?: return null
    val base = "${cacheTokenCount(d.cached)} of ${cacheTokenCount(d.totalInput)} cached " +
        "(${d.percentLabel}) · ${cacheTokenCount(d.uncached)} uncached" +
        if (d.cacheWrite > 0) ", ${cacheTokenCount(d.cacheWrite)} cache write" else ""
    val withAppend = d.appendedMessages?.let { base + " · appended +$it" } ?: base
    // A warm restart or provider switch collapses with the healthy run;
    // its expanded compact row still says where it sat, with no
    // eviction explanation.
    val components = CacheDiagnostics.firstDiffComponents(row.firstDiff)
    return when {
        "firstRequestRestart" in components -> withAppend + " · after restart"
        "firstRequestProviderSwitch" in components -> withAppend + " · after provider switch"
        else -> withAppend
    }
}

/**
 * Display grouping for the expanded panel: consecutive healthy rows of
 * the same class collapse into one summary line (per-request numbers
 * behind a tap), because a long healthy turn otherwise repeats a bar,
 * a cached count, and a compact line for every fine request. Problem
 * rows are never grouped; each keeps its full detail and explanation.
 */
internal fun cacheRequestDisplayGroups(
    rows: List<UsageEventEntity>,
    problemKinds: List<List<String>>,
): List<IntRange> {
    val groups = mutableListOf<IntRange>()
    var i = 0
    while (i < rows.size) {
        if (problemKinds.getOrElse(i) { emptyList() }.isNotEmpty()) {
            groups += i..i
            i++
            continue
        }
        val label = cacheClassLabel(rows[i])
        var end = i
        while (end + 1 < rows.size &&
            problemKinds.getOrElse(end + 1) { emptyList() }.isEmpty() &&
            cacheClassLabel(rows[end + 1]) == label
        ) end++
        groups += i..end
        i = end + 1
    }
    return groups
}

/** One-line summary for a collapsed healthy group, percent range only. */
internal fun cacheHealthyGroupLabel(rows: List<UsageEventEntity>, range: IntRange): String {
    val group = range.map { rows[it] }
    val percents = group.filter(::validCacheUsage)
        .map { it.cachedTokens * 100.0 / it.inputTokens }
    val percentLabel = when {
        percents.isEmpty() -> "unavailable"
        percents.min() == percents.max() ->
            String.format(Locale.US, "%.1f%%", percents.min())
        else -> String.format(Locale.US, "%.1f-%.1f%%", percents.min(), percents.max())
    }
    val allAppend = group.all { row ->
        CacheDiagnostics.firstDiffComponents(row.firstDiff)
            .any { it == "append" || it.startsWith("append(+") }
    }
    val classLabel = cacheClassLabel(group.first())?.let { "$it " } ?: ""
    val subject = if (range.first == range.last) "Request ${range.first + 1}"
        else "Requests ${range.first + 1}-${range.last + 1}"
    return "$subject $classLabel" + (if (allAppend) "healthy append" else "healthy") +
        " · $percentLabel · tap to expand"
}

/** Last headline request percent, or null when that row did not report usage. */
internal fun lastCacheRequestDetail(rows: List<UsageEventEntity>): CacheRequestDetail? =
    headlineCacheRows(rows).lastOrNull()?.let(::cacheRequestDetail)

/**
 * Rows the headline hit rate describes: main-class rows when the turn has
 * any, so compaction, subagent, and vision usage cannot drag the headline
 * down or fake a miss. A footer with only auxiliary rows (a side question,
 * a lone compaction) headlines those rows instead of going unavailable.
 * Cost totals are computed over every row separately and keep aux spend.
 */
internal fun headlineCacheRows(rows: List<UsageEventEntity>): List<UsageEventEntity> =
    rows.filter(::isMainCacheRow).ifEmpty { rows }

internal fun cacheUsageSummary(rows: List<UsageEventEntity>): CacheUsageSummary {
    val headline = headlineCacheRows(rows)
    val noSupport = headline.count(::hasNoCacheSupport)
    val known = headline.filter { validCacheUsage(it) && !hasNoCacheSupport(it) }
    return CacheUsageSummary(
        input = known.sumOf { it.inputTokens },
        cached = known.sumOf { it.cachedTokens.coerceIn(0, it.inputTokens) },
        hits = known.count { isCacheHit(it.cachedTokens, it.inputTokens) },
        partials = known.count { isCachePartial(it.cachedTokens, it.inputTokens) },
        misses = known.count { it.cachedTokens <= 0 },
        unknown = headline.size - known.size - noSupport,
        noSupport = noSupport,
    )
}

/**
 * Rows arrive in recorded request order; unknown latest usage must not
 * reuse an older hit. While running, the indicator follows the latest
 * headline row, so an auxiliary request landing mid-turn does not replace
 * the main hit rate with its own cold class.
 */
internal fun cacheIndicatorSummary(rows: List<UsageEventEntity>, running: Boolean): CacheUsageSummary =
    cacheUsageSummary(if (running) headlineCacheRows(rows).takeLast(1) else rows)

/** Cache reads only; cache writes and uncached input are separate charges. */
internal fun cacheReadCost(row: UsageEventEntity, price: ModelsDev.CachePrices?): Double? =
    if (!validCacheUsage(row)) null
    else if (row.cachedTokens <= 0) 0.0
    else price?.takeIf { it.read != null }?.let { row.cachedTokens.coerceIn(0, row.inputTokens.coerceAtLeast(0)) / 1_000_000.0 * it.read!! }

/** Input charges on a miss include any cache creation premium, never output. */
internal fun cacheMissCost(row: UsageEventEntity, price: ModelsDev.CachePrices?): Double? {
    if (!validCacheUsage(row)) return null
    val cached = row.cachedTokens.coerceIn(0, row.inputTokens)
    val writes = row.cacheWriteTokens.coerceIn(0, row.inputTokens - cached)
    val uncached = row.inputTokens - cached - writes
    // No miss tokens means the miss charge is provably $0, whatever the
    // price table knows; returning null here poisoned turn totals.
    if (uncached == 0L && writes == 0L) return 0.0
    if (writes > 0 && price?.write == null) return null
    return price?.let { (uncached * it.input + writes * (it.write ?: 0.0)) / 1_000_000.0 }
}

/** Total estimated input cost: uncached + cached reads + cache writes, excluding output. */
internal fun totalInputCost(row: UsageEventEntity, price: ModelsDev.CachePrices?): Double? {
    if (!validCacheUsage(row) || price == null) return null
    val cached = row.cachedTokens.coerceIn(0, row.inputTokens)
    val writes = row.cacheWriteTokens.coerceIn(0, row.inputTokens - cached)
    val uncached = row.inputTokens - cached - writes
    if (cached > 0 && price.read == null) return null
    if (writes > 0 && price.write == null) return null
    return (uncached * price.input + cached * (price.read ?: 0.0) + writes * (price.write ?: 0.0)) / 1_000_000.0
}

/** What caching saved versus paying full input price for the cached tokens. */
internal fun cacheSavings(row: UsageEventEntity, price: ModelsDev.CachePrices?): Double? {
    if (!validCacheUsage(row)) return null
    val cached = row.cachedTokens.coerceIn(0, row.inputTokens)
    // Zero cached tokens saved exactly $0 even when the read price is
    // unknown. Null here made one cold row erase the whole turn's
    // savings total and inflated the dashboard's unknown-savings count.
    if (cached == 0L) return 0.0
    if (price?.read == null) return null
    return cached * (price.input - price.read) / 1_000_000.0
}

/**
 * Turn cost/savings as a known subtotal plus an unpriced-row count,
 * mirroring the cost dashboard. One unreported or unpriceable row must
 * not hide every other row's money behind "unavailable"; the count
 * keeps the subtotal from reading as an exact total. Null subtotal
 * only when no row could be priced at all.
 */
internal data class TurnCostTotals(
    val knownInputCost: Double?,
    val unknownCostRows: Int,
    val knownSavings: Double?,
    val unknownSavingsRows: Int,
    /**
     * Compaction rows split out of the headline totals above:
     * [knownInputCost] and [knownSavings] cover non-compaction
     * rows only, so a fold's spend never inflates or hides inside
     * the main headline. Null when no compaction row could be
     * priced; [compactionRows] counts compaction rows either way.
     */
    val compactionKnownInputCost: Double? = null,
    val compactionUnknownCostRows: Int = 0,
    val compactionKnownSavings: Double? = null,
    val compactionUnknownSavingsRows: Int = 0,
    val compactionRows: Int = 0,
)

/** True for compaction-class rows, whose cost/hit report separately. */
internal fun isCompactionCacheRow(row: UsageEventEntity): Boolean =
    row.cacheClass == "compaction"

/**
 * Hit summary over compaction rows only, separate from the main
 * headline: a warm fold at 98% and a cold transcript at 0% are
 * compaction economics, not main-prefix health.
 */
internal fun compactionCacheSummary(rows: List<UsageEventEntity>): CacheUsageSummary? {
    val compaction = rows.filter(::isCompactionCacheRow)
    if (compaction.isEmpty()) return null
    val noSupport = compaction.count(::hasNoCacheSupport)
    val known = compaction.filter { validCacheUsage(it) && !hasNoCacheSupport(it) }
    return CacheUsageSummary(
        input = known.sumOf { it.inputTokens },
        cached = known.sumOf { it.cachedTokens.coerceIn(0, it.inputTokens) },
        hits = known.count { isCacheHit(it.cachedTokens, it.inputTokens) },
        partials = known.count { isCachePartial(it.cachedTokens, it.inputTokens) },
        misses = known.count { it.cachedTokens <= 0 },
        unknown = compaction.size - known.size - noSupport,
        noSupport = noSupport,
    )
}

internal fun turnCostTotals(
    rows: List<UsageEventEntity>,
    prices: List<ModelsDev.CachePrices?>,
): TurnCostTotals {
    var cost = 0.0
    var costKnown = 0
    var savings = 0.0
    var savingsKnown = 0
    var compactionCost = 0.0
    var compactionCostKnown = 0
    var compactionSavings = 0.0
    var compactionSavingsKnown = 0
    var compactionRows = 0
    rows.forEachIndexed { index, row ->
        if (isCompactionCacheRow(row)) {
            compactionRows++
            totalInputCost(row, prices.getOrNull(index))
                ?.let { compactionCost += it; compactionCostKnown++ }
            cacheSavings(row, prices.getOrNull(index))
                ?.let { compactionSavings += it; compactionSavingsKnown++ }
        } else {
            totalInputCost(row, prices.getOrNull(index))?.let { cost += it; costKnown++ }
            cacheSavings(row, prices.getOrNull(index))?.let { savings += it; savingsKnown++ }
        }
    }
    val headlineRows = rows.size - compactionRows
    return TurnCostTotals(
        knownInputCost = if (costKnown > 0) cost else null,
        unknownCostRows = headlineRows - costKnown,
        knownSavings = if (savingsKnown > 0) savings else null,
        unknownSavingsRows = headlineRows - savingsKnown,
        compactionKnownInputCost =
            if (compactionCostKnown > 0) compactionCost else null,
        compactionUnknownCostRows = compactionRows - compactionCostKnown,
        compactionKnownSavings =
            if (compactionSavingsKnown > 0) compactionSavings else null,
        compactionUnknownSavingsRows = compactionRows - compactionSavingsKnown,
        compactionRows = compactionRows,
    )
}

/** Meta list prices live in ModelsDev so usage persistence and UI share one table. */
internal fun metaCachePrices(model: String, inputTokens: Long): ModelsDev.CachePrices? =
    ModelsDev.metaCachePrices(model, inputTokens)

/**
 * The price saved with the request when its endpoint matched the catalog exactly; otherwise the
 * catalog's list price for the model (custom endpoints and proxies never match exactly), and
 * nothing at all when the catalog does not know the model. Local models are free.
 */
internal fun cachePricesFor(row: UsageEventEntity): ModelsDev.CachePrices? {
    // ChatGPT-plan usage is subscription, not API billing: unknown
    // price, never OpenAI API rates. Stored id (v33) is authoritative;
    // the legacy display-name prefix covers pre-v33 rows.
    if (ModelsDev.isPlanUsage(row.providerId, row.providerName)) return null
    row.inputPrice?.let { return ModelsDev.CachePrices(it, row.cacheReadPrice, row.cacheWritePrice, row.outputPrice) }
    metaCachePrices(row.model, row.inputTokens)?.let { return it }
    // Explicit ":free" variants price at zero; findCost must not borrow the
    // paid sibling listing. A saved exact-endpoint price above still wins.
    if (ModelsDev.isExplicitFreeModel(row.model)) return ModelsDev.CachePrices(0.0, 0.0, 0.0, output = 0.0)
    if (com.androidharness.app.local.LocalModelCatalog.isLocal(row.model)) return ModelsDev.CachePrices(0.0, 0.0, 0.0)
    // Same price resolution as every aggregate surface (catalog, then
    // the offline static table): consulting the catalog alone left
    // the footer "unknown" for static-table models (claude-sonnet-4
    // with no catalog loaded) that session cost priced fine.
    // Multipliers become absolute rates; an unpublished cache rate
    // stays null, never a fraction of input.
    // Stored catalog key (v33) pins pricing to the serving provider;
    // legacy rows without one keep the previous model-only lookup.
    val cost = com.androidharness.app.llm.ModelPrices.costFor(
        row.model, providerKey = row.providerKey,
        perRequestInputTokens = row.inputTokens) ?: return null
    return ModelsDev.CachePrices(
        input = cost.input,
        read = if (cost.cacheReadKnown) cost.input * cost.cacheRead else null,
        write = if (cost.cacheWriteKnown) cost.input * cost.cacheWrite else null,
        output = cost.output,
    )
}

private fun cacheMoney(cost: Double): String = when {
    cost == 0.0 -> "$0"
    cost < 0.0001 -> "<$0.0001"
    else -> String.format(Locale.US, "$%.4f", cost)
}

/**
 * Turn footer in Material 3 Expressive style: a speed pill and a tonal cache pill whose
 * ring fills to the hit rate while the percentage rolls up to it. Tapping springs the
 * pill open into a panel with the cost, a wavy meter and one bar per request, which
 * cascade in one after another.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CacheUsageFooter(
    rows: List<UsageEventEntity>,
    running: Boolean = false,
    speed: TurnSpeed? = null,
) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    var copiedProblemCache by remember(rows) { mutableStateOf(false) }
    val speedLabel = turnPerformanceLabel(null, speed?.copy(firstTokenMs = null))
    if (rows.isEmpty() && speedLabel.isBlank()) return
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val summary = remember(rows) { cacheUsageSummary(rows) }
    val indicator = remember(rows, running) { cacheIndicatorSummary(rows, running) }
    val prices = remember(rows) { rows.map(::cachePricesFor) }
    val approximate = remember(rows) { rows.any { it.inputPrice == null } }
    val totals = remember(rows, prices) { turnCostTotals(rows, prices) }
    val total = totals.knownInputCost
    val savings = totals.knownSavings
    val scheme = MaterialTheme.colorScheme
    val successColor = LocalStatusColors.current.success
    val hit = indicator.rate != null && isCacheHit(indicator.cached, indicator.input)
    val partial = indicator.rate != null && isCachePartial(indicator.cached, indicator.input)
    val missed = indicator.rate != null && indicator.cached == 0L
    val warningColor = LocalStatusColors.current.warning
    val rate = (indicator.rate ?: 0.0).toFloat() / 100f
    // Fills from empty the first time it shows, then glides to each new request's rate.
    val ring = remember { Animatable(0f) }
    LaunchedEffect(rate) { ring.animateTo(rate, spring(dampingRatio = 0.7f, stiffness = 120f)) }
    val container by animateColorAsState(when {
        expanded -> scheme.secondaryContainer
        missed -> scheme.errorContainer.copy(alpha = 0.6f)
        else -> scheme.surfaceContainerHigh
    }, spring(stiffness = 500f), label = "Cache pill color")
    val onContainer = when {
        expanded -> scheme.onSecondaryContainer
        missed -> scheme.onErrorContainer
        else -> scheme.onSurfaceVariant
    }
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, spring(dampingRatio = 0.55f, stiffness = 500f), label = "Cache chevron")
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val squish by animateFloatAsState(if (pressed) 0.94f else 1f, spring(dampingRatio = 0.5f, stiffness = 700f), label = "Cache pill press")
    val corner by animateDpAsState(if (pressed) 10.dp else 50.dp, spring(dampingRatio = 0.6f, stiffness = 600f), label = "Cache pill corner")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (speedLabel.isNotBlank()) {
                Row(
                    Modifier.background(scheme.surfaceContainerHigh, CircleShape).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Filled.Bolt, null, Modifier.size(13.dp), tint = scheme.primary)
                    Text(speedLabel, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1)
                }
            }
            Spacer(Modifier.weight(1f))
            Row(
                Modifier
                    .graphicsLayer { scaleX = squish; scaleY = squish }
                    .clip(RoundedCornerShape(corner))
                    .background(container)
                    .clickable(interactionSource = interaction, indication = ripple(), enabled = rows.isNotEmpty()) { expanded = !expanded }
                    .padding(start = 6.dp, end = if (rows.isNotEmpty()) 6.dp else 10.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (indicator.rate != null) CacheRing({ ring.value },
                    if (hit) successColor else if (partial) warningColor else scheme.error,
                    scheme.outlineVariant.copy(alpha = .5f),
                    hit, Modifier.size(20.dp).semantics {
                        contentDescription = uiContext.getString(when {
                            hit -> R.string.ui_cache_hit
                            partial -> R.string.ui_cache_partial
                            else -> R.string.ui_cache_missed
                        })
                    })
                Text(
                    (if (rows.none(::isMainCacheRow) &&
                        rows.any(::isCompactionCacheRow)) "Compaction · " else "") +
                    when {
                        indicator.rate == null -> indicator.label
                        missed -> uiContext.getString(R.string.ui_cache_missed)
                        else -> uiContext.getString(
                            if (partial) R.string.ui_cache_partial else R.string.ui_cache_hit) + " · " +
                            (if (ring.value >= rate - 0.0005f) cachePercentage(indicator.cached, indicator.input)
                             else String.format(Locale.US, "%.1f", ring.value * 100f)) + "%"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    color = onContainer,
                    maxLines = 1,
                )
                androidx.compose.animation.AnimatedVisibility(running,
                    enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.expandHorizontally(),
                    exit = androidx.compose.animation.fadeOut(tween(90)) + androidx.compose.animation.shrinkHorizontally(tween(160))) {
                    Text(uiContext.getString(R.string.ui_last_completed).trimStart(' ', '·').trim(),
                        style = MaterialTheme.typography.labelSmall, color = onContainer.copy(alpha = .7f), maxLines = 1)
                }
                if (rows.isNotEmpty()) Box(Modifier.size(22.dp).background(scheme.surfaceContainerHighest.copy(alpha = .7f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.ExpandMore,
                        if (expanded) uiContext.getString(R.string.ui_hide_cache_details) else uiContext.getString(R.string.ui_show_cache_details),
                        Modifier.size(16.dp).graphicsLayer { rotationZ = chevron }, tint = onContainer)
                }
            }
        }
        androidx.compose.animation.AnimatedVisibility(expanded,
            enter = androidx.compose.animation.fadeIn(tween(180)) +
                androidx.compose.animation.expandVertically(spring(dampingRatio = 0.7f, stiffness = 380f), expandFrom = Alignment.Top) +
                androidx.compose.animation.scaleIn(spring(dampingRatio = 0.6f, stiffness = 420f), initialScale = 0.92f,
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f)),
            // Closing is quick and decisive; only opening gets the springy overshoot.
            exit = androidx.compose.animation.fadeOut(tween(90)) +
                androidx.compose.animation.shrinkVertically(tween(170, easing = androidx.compose.animation.core.FastOutLinearInEasing), shrinkTowards = Alignment.Top) +
                androidx.compose.animation.scaleOut(tween(120), targetScale = 0.96f,
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f))) {
            Surface(color = scheme.surfaceContainerLow, shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (summary.rate == null) "–" else cachePercentage(summary.cached, summary.input) + "%",
                            style = MaterialTheme.typography.headlineMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            color = if (isCacheHit(summary.cached, summary.input)) successColor
                                else if (isCachePartial(summary.cached, summary.input)) warningColor else scheme.error)
                        Text(uiContext.getString(R.string.ui_of_input_tokens_served_from_cache, (summary.cached).toString(), (summary.input).toString()),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 5.dp))
                    }
                    val meter = remember { Animatable(0f) }
                    val target = ((summary.rate ?: 0.0) / 100.0).toFloat()
                    LaunchedEffect(target) { meter.animateTo(target, spring(dampingRatio = 0.75f, stiffness = 90f)) }
                    com.androidharness.app.ui.common.AppLinearProgressIndicator(progress = { meter.value }, modifier = Modifier.fillMaxWidth(),
                        color = if (isCacheHit(summary.cached, summary.input)) successColor
                            else if (isCachePartial(summary.cached, summary.input)) warningColor else scheme.error,
                        trackColor = scheme.surfaceContainerHighest)
                    lastCacheRequestDetail(rows)?.let { last ->
                        Text("Cumulative this turn: " +
                            (if (summary.rate == null) "unavailable" else cachePercentage(summary.cached, summary.input) + "%") +
                            " · Last request: ${last.percentLabel} " +
                            "(${cacheTokenCount(last.cached)} of ${cacheTokenCount(last.totalInput)} input tokens cached, " +
                            "${cacheTokenCount(last.notCached)} not cached)",
                            style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                    if (summary.rate != null) Text("Headline requests: ${summary.countsLabel}",
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    if (running) Text(uiContext.getString(R.string.ui_last_completed_request, (indicator.label)),
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    val costLabel = uiContext.getString(R.string.ui_input_cost_this_turn)
                    Row(Modifier.fillMaxWidth().background(scheme.surfaceContainer, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(costLabel, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text(total?.let {
                            "est. ${cacheMoney(it)}" +
                                if (totals.unknownCostRows > 0)
                                    " + ${totals.unknownCostRows} unpriced" else ""
                        } ?: uiContext.getString(R.string.ui_unavailable),
                            style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
                    }
                    if (approximate && total != null) Text(uiContext.getString(R.string.code_cache_catalog_price),
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    if (savings != null && savings > 0) Text(uiContext.getString(R.string.ui_cache_savings_this_turn,
                        "est. ${cacheMoney(savings)}" +
                            if (totals.unknownSavingsRows > 0)
                                " + ${totals.unknownSavingsRows} unpriced" else ""),
                        style = MaterialTheme.typography.labelSmall, color = successColor)
                    // Compaction spend and hit rate, separate from
                    // the main headline cost/rate above: a fold is
                    // its own economics, not main-prefix health.
                    val compactionSummary = remember(rows) { compactionCacheSummary(rows) }
                    if (compactionSummary != null) {
                        Row(Modifier.fillMaxWidth().background(scheme.surfaceContainer, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Compaction (separate from main headline): " +
                                compactionSummary.label,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            Text(totals.compactionKnownInputCost?.let {
                                "est. ${cacheMoney(it)}" +
                                    if (totals.compactionUnknownCostRows > 0)
                                        " + ${totals.compactionUnknownCostRows} unpriced" else ""
                            } ?: uiContext.getString(R.string.ui_unavailable),
                                style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
                        }
                        Text("${cacheTokenCount(compactionSummary.cached)} of " +
                            "${cacheTokenCount(compactionSummary.input)} compaction input " +
                            "tokens cached · ${compactionSummary.countsLabel}" +
                            (totals.compactionKnownSavings?.takeIf { it > 0 }?.let {
                                " · compaction cache savings est. ${cacheMoney(it)}"
                            } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant)
                    }
                    Text(uiContext.getString(R.string.ui_estimated_total_input_including_cached_uncached_and),
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    val problemKinds = remember(rows) { cacheProblemKindsByRow(rows) }
                    val hasProblems = problemKinds.any { it.isNotEmpty() }
                    cacheProblemSummary(rows)?.let { problemSummary ->
                        Text(problemSummary, style = MaterialTheme.typography.labelSmall, color = scheme.error)
                    }
                    pendingToolSchemaFold(rows)?.let { pending ->
                        Text(
                            uiContext.getString(
                                R.string.ui_pending_tool_schemas,
                                pending.count.toString(),
                                pending.namesLabel(),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    // One tap copies or shares every problem request
                    // in full, byte-identical payload either way.
                    // Above the request rows, inside the expanded
                    // panel scroll area, reachable without scrolling
                    // past healthy groups. Disabled with a clear
                    // empty label when nothing went wrong.
                    val exportText = {
                        problemCacheExportText(
                            rows,
                            costLabel = total?.let {
                                "est. ${cacheMoney(it)}" +
                                    if (totals.unknownCostRows > 0)
                                        " + ${totals.unknownCostRows} unpriced requests" else ""
                            },
                            savingsLabel = savings?.takeIf { it > 0 }
                                ?.let {
                                    "est. ${cacheMoney(it)}" +
                                        if (totals.unknownSavingsRows > 0)
                                            " + ${totals.unknownSavingsRows} unpriced requests" else ""
                                },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                exportText()?.let { text ->
                                    // Same size rule as Share: past the
                                    // clipboard cap the full export
                                    // shares as a file (with toast)
                                    // instead of silently failing, and
                                    // the button must not claim Copied
                                    // for a payload that went to a file.
                                    copyToClipboard(
                                        uiContext,
                                        uiContext.getString(R.string.ui_problem_cache_requests),
                                        text,
                                    )
                                    copiedProblemCache = !CopyText.needsFile(text)
                                }
                            },
                            enabled = hasProblems,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(
                                if (copiedProblemCache && hasProblems) Icons.Filled.Check
                                else Icons.Filled.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                uiContext.getString(
                                    when {
                                        !hasProblems -> R.string.ui_copy_problem_cache_none
                                        copiedProblemCache -> R.string.ui_copied_problem_cache
                                        else -> R.string.ui_copy_problem_cache
                                    },
                                ),
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                exportText()?.let { text ->
                                    shareText(
                                        uiContext,
                                        uiContext.getString(R.string.ui_problem_cache_requests),
                                        text,
                                    )
                                }
                            },
                            enabled = hasProblems,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(
                                Icons.Filled.Share,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                uiContext.getString(
                                    if (hasProblems) R.string.ui_share_problem_cache
                                    else R.string.ui_share_problem_cache_none,
                                ),
                            )
                        }
                    }
                    Text(uiContext.getString(R.string.ui_problem_cache_diagnostics_only),
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    if (summary.unknown > 0) Text(uiContext.getString(R.string.ui_requests_did_not_report_cache_usage_excluded, (summary.unknown).toString()),
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    // Aux rows are labeled below but not in the
                    // headline rate; compaction cost/hit have their
                    // own line above. Say so instead of letting the
                    // numbers look inconsistent.
                    if (hasProblems && rows.any { !isMainCacheRow(it) } && rows.any(::isMainCacheRow)) Text(
                        "Headline rate and cost cover main requests only. " +
                            "Compaction cost and hit rate are reported separately " +
                            "above; subagent, vision and other auxiliary requests " +
                            "are labeled below and counted in cost, not in the " +
                            "headline hit rate.",
                        style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    // Healthy runs collapse to one summary line each;
                    // problem rows always render in full.
                    cacheRequestDisplayGroups(rows, problemKinds).forEach { range ->
                        if (problemKinds[range.first].isNotEmpty()) {
                            CacheRequestRow(range.first, rows[range.first], successColor, problemKinds[range.first])
                        } else {
                            CacheHealthyGroupRow(rows, range, successColor)
                        }
                    }
                }
            }
        }
    }
}

/** Ring that sweeps to the hit rate, with a check or cross that pops in once it lands. */
@Composable
private fun CacheRing(progress: () -> Float, color: androidx.compose.ui.graphics.Color, track: androidx.compose.ui.graphics.Color,
    hit: Boolean, modifier: Modifier) {
    val pop = remember(hit) { Animatable(0f) }
    LaunchedEffect(hit) { kotlinx.coroutines.delay(250); pop.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 500f)) }
    Box(modifier, contentAlignment = Alignment.Center) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            val stroke = 2.5.dp.toPx()
            val inset = stroke / 2
            val arcSize = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke)
            val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
            drawArc(track, 0f, 360f, false, topLeft, arcSize, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
            drawArc(color, -90f, 360f * progress().coerceIn(0f, 1f), false, topLeft, arcSize,
                style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        Icon(if (hit) Icons.Filled.Check else Icons.Filled.Close, null,
            Modifier.size(11.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value }, tint = color)
    }
}

/**
 * Collapsed healthy run: one summary line with the percent range.
 * Tapping expands to the individual compact rows; tapping again
 * collapses. Problem rows never pass through here.
 */
@Composable
private fun CacheHealthyGroupRow(
    rows: List<UsageEventEntity>,
    range: IntRange,
    success: androidx.compose.ui.graphics.Color,
) {
    val scheme = MaterialTheme.colorScheme
    var expanded by androidx.compose.runtime.saveable.rememberSaveable(range.first) {
        mutableStateOf(false)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(scheme.surfaceContainer)
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                cacheHealthyGroupLabel(rows, range),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Icon(
                if (expanded) Icons.Filled.ExpandLess else Icons.Default.ExpandMore,
                if (expanded) "Collapse healthy requests" else "Expand healthy requests",
                Modifier.size(16.dp),
                tint = scheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            range.forEach { i -> CacheRequestRow(i, rows[i], success, emptyList()) }
        }
    }
}

/** One request: a bar of its cached share that grows in, each row arriving a beat after the last. */
@Composable
private fun CacheRequestRow(index: Int, row: UsageEventEntity, success: androidx.compose.ui.graphics.Color, problemKinds: List<String>) {
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val valid = validCacheUsage(row)
    val share = if (valid) row.cachedTokens.toFloat() / row.inputTokens.coerceAtLeast(1) else 0f
    val arrive = remember { Animatable(0f) }
    val fill = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(40L * index.coerceAtMost(12))
        arrive.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = 420f))
    }
    LaunchedEffect(share) {
        kotlinx.coroutines.delay(40L * index.coerceAtMost(12) + 80)
        fill.animateTo(share, spring(dampingRatio = 0.8f, stiffness = 160f))
    }
    Column(Modifier.fillMaxWidth().graphicsLayer {
        alpha = arrive.value
        translationY = (1f - arrive.value) * 10.dp.toPx()
    }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(uiContext.getString(R.string.ui_request, (index + 1).toString()) +
                (cacheClassLabel(row)?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f))
            Text(
                if (!valid) uiContext.getString(R.string.ui_unavailable) else "${row.cachedTokens} cached",
                style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
            )
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(scheme.surfaceContainerHighest)) {
            if (valid) Box(Modifier.fillMaxHeight().fillMaxWidth(fill.value.coerceIn(0f, 1f)).clip(CircleShape)
                .background(when {
                    isCacheHit(row.cachedTokens, row.inputTokens) -> success
                    isCachePartial(row.cachedTokens, row.inputTokens) ->
                        LocalStatusColors.current.warning
                    else -> scheme.error
                }))
        }
        // Healthy rows: compact numbers only, no explanation. Problem
        // rows keep the full denominator detail and explanation.
        (if (problemKinds.isNotEmpty()) cacheRequestDetailLine(row) else cacheRequestCompactLine(row))?.let { detail ->
            Text(detail, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        if (problemKinds.isNotEmpty()) {
            cacheMissReason(row, force = true)?.let { reason ->
                Text(reason, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            if ("drop" in problemKinds) Text(
                "Cached tokens fell versus the previous main request by more than " +
                    "cache-block rounding allows and no recorded local change explains. " +
                    "Provider expiry, eviction, or cold routing are possibilities, " +
                    "not a proven cause.",
                style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            if ("unreported" in problemKinds) Text(
                "Cache usage was not reported or was invalid for this request, so " +
                    "no hit rate is shown instead of fake zeros.",
                style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
    }
}
