package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.workspace.UnboundedFileFs
import com.androidharness.app.workspace.WorkspaceFs

/**
 * Small pure sub-clusters of the run() main loop, extracted verbatim from
 * AgentEngine: image-relief count, execution workspace selection, round
 * blocked-tool additions, pending cache-prefix preparation, stall
 * windows, and the image-count hard cap. The loop itself (streaming,
 * steering, guards, fold triggers) stays in AgentEngine; these helpers
 * take every input explicitly and preserve the original evaluation
 * order and laziness, so request bytes, cache identity, and event
 * sequence are unchanged.
 */
internal object RunLoopHelpers {

    /**
     * Images to relieve at the turn boundary. [estimate] and [ceiling]
     * are only evaluated when summaries are off, estimate first, exactly
     * as the inline code did.
     */
    fun relieveImages(
        summariesEnabled: Boolean,
        estimate: () -> Int,
        ceiling: () -> Int,
    ): Int = if (summariesEnabled) 0 else {
        val estimate = estimate()
        val ceiling = ceiling()
        if (estimate <= ceiling) 0
        else (estimate - ceiling + AgentEngine.IMAGE_ESTIMATE_TOKENS - 1) /
            AgentEngine.IMAGE_ESTIMATE_TOKENS
    }

    /** Open path resolution only on real-filesystem workspaces under full access. */
    fun execWorkspace(sandboxOff: Boolean, workspace: WorkspaceFs): WorkspaceFs =
        if (sandboxOff && !workspace.isSaf && workspace.shellRoot != null) {
            UnboundedFileFs(workspace.shellRoot!!)
        } else {
            workspace
        }

    /**
     * Round blocked tools plus the loop-guard/vision additions. Tools
     * stay attached across loop-guard stages, vision loss and mode
     * switches; forbidden calls are gated at execution instead of
     * removing schemas and breaking the prefix.
     */
    fun roundBlockedTools(
        roundBlockedTools: Map<String, String>,
        loopBlockTodo: Boolean,
        visionAvailable: Boolean,
    ): Map<String, String> = roundBlockedTools + buildMap {
        if (loopBlockTodo) put("todo_write",
            "Loop guard: todo_write is blocked this round. Do substantive work or answer instead of updating the task list.")
        if (!visionAvailable) {
            put("view_chat_image", "Image input is unavailable this turn; you cannot inspect images.")
            put("zoom_chat_image", "Image input is unavailable this turn; you cannot zoom images.")
        }
    }

    /**
     * The pending cache-prefix record for one main request. Identity,
     * hashes, and [identityInputs] are computed in the original order
     * ([identityInputs] last, after the diagnostic hashes), so the
     * recorded identity detail is byte-identical to the inline calls.
     */
    fun pendingPrefix(
        sessionId: String,
        requestSystemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        config: ProviderConfig,
        requestOptions: RequestOptions,
        changeLabel: String?,
        identityInputs: () -> CachePrefixLogger.RequestIdentity,
    ): CachePrefixLogger.Pending = CachePrefixLogger.prepare(
        sessionId, requestSystemPrompt, tools, messages,
        identity = config.type.name + "|" + config.baseUrl + "|" + config.model,
        changeLabel = changeLabel,
        hashes = com.androidharness.app.llm.PromptCachePolicy.diagnosticHashes(
            config, requestOptions, requestSystemPrompt, tools),
        identityInputs = identityInputs())

    /** User stall window, effective stall window, and first-output window. */
    data class StallWindows(
        val userStall: Long,
        val stallWindow: Long,
        val firstOutputWindow: Long,
    )

    fun stallWindows(
        streamStallTimeoutSeconds: Int,
        managedFallback: Boolean,
        localChat: Boolean,
        requestOptions: RequestOptions,
        config: ProviderConfig,
    ): StallWindows {
        // The router guards each attempt with the user's window (10 min for local
        // models), so the outer guard waits a little longer than either.
        val userStall = StreamRetrier.stallTimeoutMs(streamStallTimeoutSeconds)
        val stallWindow: Long = if (managedFallback) maxOf(userStall, 600_000) + 10_000
            else if (localChat) maxOf(userStall, 600_000) else userStall
        val firstOutputWindow = StreamRetrier.firstOutputWindow(stallWindow, requestOptions, config)
        return StallWindows(userStall, stallWindow, firstOutputWindow)
    }

    /**
     * Hard image cap after a provider image-count rejection: the
     * smaller of one below the present count and any cap stated in
     * the error, floored at one.
     */
    fun imageCountHardMax(present: Int, statedCap: Int?): Int =
        minOf(present - 1, statedCap ?: (present - 1)).coerceAtLeast(1)
}
