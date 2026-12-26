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
        val worldBookEnabled = agentContextEnabled && replySettings.worldBookEnabled &&
            conversation.personalizationEnabled
        var worldBookLoaded = false
        val worldBookPlan = if (worldBookEnabled) {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                when (val loaded = com.androidharness.app.data.WorldBook.load(workspace, host.worldBookFallbacks())) {
                    is com.androidharness.app.data.WorldBook.LoadResult.Loaded -> {
                        worldBookLoaded = true
                        com.androidharness.app.data.WorldBook.match(
                            book = loaded.book,
                            userTexts = history.filter { it.role == Role.USER }
                                .takeLast(101).map { it.text },
                            characterIds = listOfNotNull(
                                conversation.agent?.id,
                                conversation.agent?.name,
                            ),
                        )
                    }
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
        val alwaysEphemeral = worldBookPlan.ephemeral - dynamicEphemeral.toSet()
        fun manifestLine(injection: com.androidharness.app.data.WorldBook.EphemeralInjection) =
            "${injection.target}|${injection.depth}|" +
                injection.entryIds.joinToString(",") {
                    java.util.Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(it.toByteArray(Charsets.UTF_8))
                }
        // Baseline manifest: first enabled prepare pins the always
        // ephemeral set for the life of the chat. Later additions,
        // removals, retargets, or re-depths ride the volatile tail or
        // re-emit the pinned anchored text; they never rewrite the
        // anchored prefix mid-chat. Gated-off chats pin nothing.
        val baselineLines: Set<String> = if (!worldBookEnabled) {
            alwaysEphemeral.map(::manifestLine).toSet()
        } else {
            val existing = host.frozenSystemCache.peekPin(sessionId, "wb-baseline|v1")
            if (existing != null) {
                existing.lines().filter { it.isNotBlank() }.toSet()
            } else if (!worldBookLoaded) {
                // Missing/failed load pins nothing: a book that
                // appears or is fixed later must still anchor.
                alwaysEphemeral.map(::manifestLine).toSet()
            } else {
                val candidate = alwaysEphemeral.map(::manifestLine).sorted()
                host.frozenSystemCache.pinText(
                    sessionId, "wb-baseline|v1", candidate.joinToString("\n"),
                ).lines().filter { it.isNotBlank() }.toSet()
            }
        }
        val baselineAlways = alwaysEphemeral.filter {
            manifestLine(it) in baselineLines
        }
        val deferredAlways = alwaysEphemeral - baselineAlways.toSet()
        val worldBookTail = (listOf(worldBookPlan.tail) +
            dynamicEphemeral.map { it.text } + deferredAlways.map { it.text })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        // Always-active ephemeral insertions sit at a fixed history
        // anchor, so their bytes are part of the sent prefix: pin the
        // first-served text per session (persisted like the frozen
        // system prompt) so a worldbook rename or edit landing while
        // the chat is warm cannot rewrite the prefix from the anchor
        // on. New chats pin current text; a changed entry set, target,
        // or depth is a different insertion and pins fresh.
        val pinnedBaseline = baselineAlways.map { injection ->
            injection.copy(text = host.frozenSystemCache.pinText(
                sessionId,
                "wb-ephemeral|${injection.target}|${injection.depth}|" +
                    injection.entryIds.joinToString(","),
                injection.text,
            ))
        }
        val currentLines = baselineAlways.map(::manifestLine).toSet()
        val missingBaseline = (baselineLines - currentLines).mapNotNull { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val target = runCatching {
                com.androidharness.app.data.WorldBook.InjectionTarget.valueOf(parts[0])
            }.getOrNull() ?: return@mapNotNull null
            val depth = parts[1].toIntOrNull() ?: return@mapNotNull null
            val ids = parseManifestIds(parts[2]) ?: return@mapNotNull null
            val text = host.frozenSystemCache.peekPin(
                sessionId,
                "wb-ephemeral|$target|$depth|" + ids.joinToString(","),
            )
            if (text.isNullOrBlank()) null else
                com.androidharness.app.data.WorldBook.EphemeralInjection(
                    target, depth, text, ids,
                )
        }
        val worldBookPlanStable = worldBookPlan.copy(
            ephemeral = (pinnedBaseline + missingBaseline)
                .sortedWith(compareBy({ it.depth }, { it.target.name })))
        return Plan(worldBookPlan, worldBookTail, worldBookPlanStable)
    }
    /** Base64url entry ids: ids may contain commas/pipes/newlines. */
    private fun parseManifestIds(encoded: String): List<String>? {
        if (encoded.isEmpty()) return emptyList()
        return encoded.split(",").map { part ->
            runCatching {
                String(java.util.Base64.getUrlDecoder().decode(part),
                    Charsets.UTF_8)
            }.getOrNull() ?: return null
        }
    }
}
