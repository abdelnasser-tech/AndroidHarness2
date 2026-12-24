package com.androidharness.app

import kotlinx.coroutines.flow.first

/**
 * God-object slice: chat-agent start and chat-recall access extracted
 * verbatim from AppContainer. The container keeps the same call sites
 * ([AppContainer.startChatAgent] and [AppContainer.canRecallChat]
 * delegate here, and the recall tools still bind `::canRecallChat`),
 * and every member resolves at call time exactly as before —
 * including [AppContainer.workspace], declared later in the
 * container than the delegate. Session creation, profile validation,
 * model initialization, last-active bookkeeping, and the
 * ChatHistoryPolicy read check are byte-identical.
 */

internal suspend fun AppContainer.startChatAgentSession(
    profile: com.androidharness.app.data.ChatAgentProfile,
): String {
    profile.validated()
    val id = sessions.createSession(profile.name, workspace.currentProjectOnce().id,
        com.androidharness.app.data.ConversationConfig(kind = com.androidharness.app.data.ConversationKind.CHAT, agent = profile))
    chatModels.initialize(id)
    settings.setLastActiveSessionId(id)
    return id
}

internal suspend fun AppContainer.canRecallChatSession(from: String?, target: String): Boolean {
    val source = from?.let { sessions.session(it) } ?: return false
    val destination = sessions.session(target) ?: return false
    val config = com.androidharness.app.data.ConversationConfig.decode(source.conversationJson)
    return com.androidharness.app.data.ChatHistoryPolicy.canRead(config,
        com.androidharness.app.data.ConversationConfig.decode(destination.conversationJson), settings.settings.first())
}
