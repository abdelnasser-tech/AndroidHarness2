package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.withContext

/**
 * Native worldbook run preparation extracted verbatim from
 * AgentEngine.prepareRun (god-object slice): match once pre-dispatch,
 * dynamic ephemeral entries folded into the volatile tail, and
 * always-active ephemeral insertions pinned to their first-served text
 * per session. Engine dependencies arrive through [Host] (the engine's
 * own frozen cache and worldbook fallback stores, read at call time),
 * so the matched plan, tail bytes and pinned insertion bytes are
 * identical to the in-engine code. This is cache-prefix material: the
 * pin key shape, tail join and match inputs must not change without
 * treating it as a deliberate prefix rebuild.
 */
internal object RunWorldbook {

    /** Engine dependencies for [prepare]. */
    internal class Host(
        val frozenSystemCache: FrozenSystemCache,
        val worldBookFallbacks: () -> List<com.androidharness.app.data.WorldBook.Candidate>,
    )

    /** The matched plan, its volatile tail, and the stable-pinned plan. */
    internal class Plan(
        val plan: com.androidharness.app.data.WorldBook.Match,
        val tail: String,
        val stable: com.androidharness.app.data.WorldBook.Match,
    )

    suspend fun prepare(
        host: Host,
        agentContextEnabled: Boolean,
        replySettings: com.androidharness.app.data.AppSettings,
        conversation: com.androidharness.app.data.ConversationConfig,
        workspace: WorkspaceFs,
        history: List<ChatMessage>,
        sessionId: String,
    ): Plan {
        // Native worldbook: match once, pre-dispatch, against recent user
        // messages per entry scan depth. Cache-safe mapping: always-active
        // system entries join the frozen snapshot keyed by their hash,
        // dynamic system and user entries ride the volatile tail, and
        // assistant or at-depth entries are ephemeral insertions that are
        // never persisted. Personalization-off chats skip it with saved
        // memory. A missing or invalid entries file fails closed.
        val worldBookPlan = if (agentContextEnabled && replySettings.worldBookEnabled &&
            conversation.personalizationEnabled) {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                when (val loaded = com.androidharness.app.data.WorldBook.load(workspace, host.worldBookFallbacks())) {
                    is com.androidharness.app.data.WorldBook.LoadResult.Loaded ->
                        com.androidharness.app.data.WorldBook.match(
                            book = loaded.book,
                            userTexts = history.filter { it.role == Role.USER }
                                .takeLast(101).map { it.text },
                            characterIds = listOfNotNull(
                                conversation.agent?.id,
                                conversation.agent?.name,
                            ),
                        )
                    else -> com.androidharness.app.data.WorldBook.Match()
                }
            }
        } else com.androidharness.app.data.WorldBook.Match()
        // Dynamic at-depth/assistant entries churn turn to turn; in the
        // volatile tail that churn costs tail tokens only, instead of
        // moving an ephemeral insertion and re-billing history after it.
        // Always-active ephemeral entries keep their anchored placement.
        val dynamicEphemeral = worldBookPlan.ephemeral.filter { injection ->
            injection.entryIds.any { worldBookPlan.reasons[it] != "always" }
        }
        val worldBookTail = (listOf(worldBookPlan.tail) + dynamicEphemeral.map { it.text })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        // Always-active ephemeral insertions sit at a fixed history
        // anchor, so their bytes are part of the sent prefix: pin the
        // first-served text per session (persisted like the frozen
        // system prompt) so a worldbook rename or edit landing while
        // the chat is warm cannot rewrite the prefix from the anchor
        // on. New chats pin current text; a changed entry set, target,
        // or depth is a different insertion and pins fresh.
        val worldBookPlanStable = worldBookPlan.copy(
            ephemeral = (worldBookPlan.ephemeral - dynamicEphemeral.toSet())
                .map { injection ->
                    injection.copy(text = host.frozenSystemCache.pinText(
                        sessionId,
                        "wb-ephemeral|${injection.target}|${injection.depth}|" +
                            injection.entryIds.joinToString(","),
                        injection.text,
                    ))
                })
        return Plan(worldBookPlan, worldBookTail, worldBookPlanStable)
    }
}
