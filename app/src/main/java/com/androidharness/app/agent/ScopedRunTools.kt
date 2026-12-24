package com.androidharness.app.agent

import com.androidharness.app.tools.ToolRegistry

/**
 * Run-scoped Chat research tools extracted verbatim from
 * AgentEngine.prepareRun (god-object slice): the depth-scoped
 * web_search, and web_fetch / browser_read sharing its source budget.
 * Engine dependencies arrive through [Host] (the engine's own registry
 * and chat-only tools, read at call time), so the constructed tools,
 * their schemas and the shared budget are identical to the in-engine
 * code. Tool set, order and schemas are frozen-prefix material and
 * must not change here.
 */
internal object ScopedRunTools {

    /** Engine dependencies for [build]. */
    internal class Host(
        val registry: ToolRegistry,
        val chatOnlyTools: List<com.androidharness.app.tools.Tool>,
    )

    /** The scoped trio; all null outside Chat. */
    internal class Tools(
        val search: com.androidharness.app.tools.WebSearchTool?,
        val fetch: com.androidharness.app.tools.WebFetchTool?,
        val browser: com.androidharness.app.tools.BrowserReadTool?,
    ) {
        /**
         * The research extras in registry order, the browser tool
         * reading vision availability live from the run holder.
         */
        fun extra(visionAvailable: () -> Boolean): List<com.androidharness.app.tools.Tool> =
            listOfNotNull(search, fetch, browser?.forImageInput(visionAvailable))
    }

    fun build(
        host: Host,
        conversation: com.androidharness.app.data.ConversationConfig,
        searchDepth: com.androidharness.app.data.SearchDepth,
        chatImageFrequency: com.androidharness.app.data.ImageFrequency,
    ): Tools {
        // Chat gets a run-scoped web_search so the header's research depth
        // limits distinct sources per turn without touching other sessions.
        val scopedSearch = if (conversation.isChat) {
            (host.registry.get("web_search") as? com.androidharness.app.tools.WebSearchTool)?.forDepth(searchDepth,
                images = com.androidharness.app.core.ChatExperience.effectiveImageFrequency(conversation.imageFrequency, chatImageFrequency) ==
                    com.androidharness.app.data.ImageFrequency.ALWAYS)
        } else null
        // Same run budget for page reads: deep research must not only collect
        // snippets, and every read is counted against the same turn.
        val scopedFetch = if (conversation.isChat) {
            (host.registry.get("web_fetch") as? com.androidharness.app.tools.WebFetchTool)
                ?.forBudget(scopedSearch?.budget())
        } else null
        val scopedBrowser = if (conversation.isChat) {
            (host.chatOnlyTools.firstOrNull { it.name == "browser_read" } as? com.androidharness.app.tools.BrowserReadTool)
                ?.forBudget(scopedSearch?.budget())
        } else null
        return Tools(scopedSearch, scopedFetch, scopedBrowser)
    }
}
