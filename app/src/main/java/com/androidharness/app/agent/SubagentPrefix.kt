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
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SubagentPrefixContext>

    /** True when [config] would read the exact prefix the parent warmed. */
    fun reusableFor(config: ProviderConfig): Boolean =
        eligible && systemPrompt.isNotBlank() && tools.isNotEmpty() &&
            config.id == providerId && config.type.name == providerType &&
            config.baseUrl == baseUrl && config.model == model
}

object SubagentPrefix {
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
