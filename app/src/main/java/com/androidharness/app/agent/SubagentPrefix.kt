package com.androidharness.app.agent

import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ToolSchema
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The main run's frozen prefix, captured for one tool-execution round so a
 * subagent spawned in that round can reuse it verbatim.
 *
 * Reuse is only a cache win when the subagent runs on the same provider,
 * endpoint, wire type and model as the parent: a prefix cached for one
 * model is cold bytes for another, and the main system plus tool schemas
 * are far larger than the short legacy subagent prompt. [eligible] is
 * false for Chat runs, runs without agent context (local models), and
 * rounds where deferred tools are split out of the attached list, because
 * a subagent on the verbatim list could not load a deferred schema
 * mid-run the way the main loop does. Ineligible spawns keep the legacy
 * short system prompt and filtered tool list.
 *
 * Carried as a coroutine context element instead of a parameter threaded
 * through every execution helper: AgentEngine.run is near the JVM method
 * size limit, and background subagents already inherit the caller's
 * context, so the capture survives the background handoff unchanged.
 */
class SubagentPrefixContext(
    val systemPrompt: String,
    val tools: List<ToolSchema>,
    val providerId: String,
    val providerType: String,
    val baseUrl: String,
    val model: String,
    val eligible: Boolean,
    /**
     * Hash of the parent's enabled custom headers (see
     * [SubagentPrefix.headersFingerprint]); empty when the parent sent
     * none. Custom headers can carry gateway tenant or upstream-routing
     * identity, so the same provider id, endpoint and model under
     * different headers may read a different account's cache: reuse
     * there would send the full main head cold instead of the short
     * legacy prompt, pinned to the parent's routing slot.
     */
    val headersFingerprint: String = "",
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SubagentPrefixContext>

    /** True when [config] would read the exact prefix the parent warmed. */
    fun reusableFor(config: ProviderConfig): Boolean =
        eligible && systemPrompt.isNotBlank() && tools.isNotEmpty() &&
            config.id == providerId && config.type.name == providerType &&
            config.baseUrl == baseUrl && config.model == model &&
            SubagentPrefix.headersFingerprint(config.headers) == headersFingerprint
}

object SubagentPrefix {
    /**
     * Identity hash of the enabled custom headers a request carries:
     * names normalized (trimmed, lowercased, sorted), values exact and
     * length-prefixed so no name/value boundary can alias another set.
     * Values may be credentials, so only the truncated hash ever leaves
     * this function and it is held in memory only, never persisted or
     * logged. No enabled headers fingerprints as empty, matching the
     * context default for captures that predate the field.
     */
    fun headersFingerprint(
        headers: List<com.androidharness.app.llm.ProviderHeader>,
    ): String {
        val enabled = headers.filter { it.enabled }
            .map { it.name.trim().lowercase() to it.value }
            .sortedBy { it.first }
        if (enabled.isEmpty()) return ""
        val joined = enabled.joinToString("\u0000") { (name, value) ->
            name.length.toString() + ":" + name + value.length.toString() + ":" + value
        }
        return FrozenSystemCache.sha256("ah2-subagent-headers-v1\u0000" + joined).take(16)
    }

    /**
     * Session-routing key for a legacy (non-main-prefix) spawn: the
     * parent session key plus a suffix naming the shared prefix head,
     * NOT the spawn. Round-12 burst decision (hybrid unshard): spawns
     * whose frozen system head is identical share one routing slot, so
     * every spawn after the first can read the head (system + tools)
     * an earlier spawn warmed; spawns with a different head (action
     * vs read-only, different workspace identity) keep separate slots
     * because they share almost no prefix bytes anyway. History
     * divergence needs no split: prefix matching still hits the shared
     * head on that backend, and splitting by spawn guaranteed a cold
     * head on every legacy spawn's first iteration on session-routing
     * wires (OpenAI/OpenRouter prompt_cache_key + session_id, OpenCode
     * session header), sequential spawns included. It also split the
     * sticky API-key scope (RotatingKeyProvider.stickyScope and the
     * Meta learned-key scope both key on effectiveSessionKey), so a
     * spawn could land on a different saved key than the one whose
     * account cache held the head. Meta's wire key already shared one
     * prefix-class key across spawns; this aligns the session wires
     * with it. The known cost is OpenAI's soft overflow (~15
     * requests/min per prefix+key spills excess to another machine, a
     * one-time miss there, not a 429); usage rows record
     * subagentRoute=legacyShared with head/tools hashes and the
     * per-head burst60s rate so that trade stays measurable, and the
     * parent slot is never touched: the suffix keeps legacy traffic
     * off the parent's routing slot exactly as the shard did.
     *
     * Bounded so the suffix always survives: the wire key is capped at
     * 64 chars downstream (PromptCachePolicy.effectiveSessionKey), so
     * trimming the parent part keeps the key inside the cap and keeps
     * two long parent keys sharing a 64-char prefix from colliding
     * into one slot. [headHash] is hex from
     * PromptCachePolicy.routingHeadHash; anything else is filtered
     * out, and a blank head still shares the plain subagent slot.
     * Null parent stays null: no session identity means the stable
     * derived identity downstream, already shared per head.
     */
    fun legacyCacheKey(parentKey: String?, headHash: String): String? {
        val parent = parentKey?.takeIf { it.isNotBlank() } ?: return null
        val head = headHash.filter { it in '0'..'9' || it in 'a'..'f' }.take(12)
        val suffix = if (head.isEmpty()) ":subagent" else ":subagent:" + head
        return parent.take(64 - suffix.length) + suffix
    }

    /**
     * Tools a subagent must never execute, in either mode. Their schemas
     * stay attached when the main prefix is reused verbatim, so the gate
     * is at execution, matching how the main loop gates plan mode and
     * disabled switches without rewriting the tool list.
     */
    val FORBIDDEN = setOf("task", "ask_user", "remember", "todo_write")

    fun isForbidden(name: String): Boolean =
        name in FORBIDDEN || name.startsWith("subagent_")

    /**
     * Refusal text when [name] may not run inside a subagent, or null when
     * it may. [isReadOnly] is the tool's own classification; a read-only
     * subagent refuses every mutating tool even though its schema is
     * attached. Storage cards follow the same settings switch the main
     * loop gates on.
     */
    fun refusal(name: String, isReadOnly: Boolean, actionTools: Boolean, storageCards: Boolean): String? = when {
        isForbidden(name) -> "$name is not available to subagents."
        name == "request_storage_access" && !storageCards ->
            "Storage access cards are turned off in Settings, so this tool cannot run."
        !actionTools && !isReadOnly ->
            "$name is not available to a read-only subagent. Explore with read-only tools and report what should change."
        else -> null
    }

    /**
     * The subagent's first user message on the reused prefix. The system
     * prompt and tools above it are the main agent's, verbatim, so this
     * message carries everything that makes the run a subagent: the role,
     * the forbidden tools, and the live environment at its tail. The
     * shared role and environment text comes before the task so parallel
     * subagents share those bytes too and diverge only at the task.
     */
    fun firstUserMessage(
        actionTools: Boolean,
        prompt: String,
        environment: String,
        agentPrompt: String = "",
    ): String = buildString {
        append(
            if (actionTools) {
                "You are a coding subagent inside a coding harness, running under the system prompt " +
                    "and tool list above, which are shared with the main agent. You may edit files and " +
                    "run tools to complete the delegated task below, under the parent run's permission mode. "
            } else {
                "You are a read-only research subagent inside a coding harness, running under the " +
                    "system prompt and tool list above, which are shared with the main agent. " +
                    "Explore with read-only tools to answer the delegated task below. You must not " +
                    "modify anything; mutating tool calls are rejected at execution even though " +
                    "their schemas are attached. "
            },
        )
        append(
            "Where the shared instructions conflict with this message, this message wins. " +
                "You cannot ask questions, spawn subagents, save memories, or maintain the parent's " +
                "task list: task, subagent_status, subagent_wait, subagent_stop, ask_user, remember " +
                "and todo_write are rejected at execution. If something is ambiguous, state your " +
                "assumption and continue. Do not use rich reply components, web-preview directives, " +
                "or artifacts for the final answer. When reporting file properties like newlines or " +
                "byte counts, inspect with file_info rather than inferring from line counts. " +
                "Finish with a complete, self-contained answer: your final message is the ONLY thing " +
                "returned to the caller, so include file paths, line references and concrete " +
                "details, and no meta-commentary.",
        )
        if (agentPrompt.isNotBlank()) append("\n").append(agentPrompt)
        if (environment.isNotBlank()) append("\n").append(environment.trim())
        append("\n\nDelegated task:\n").append(prompt)
    }
}
