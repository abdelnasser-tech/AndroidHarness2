package com.androidharness.app

/**
 * God-object slice: engine/run-manager/cache-keepalive wiring
 * extracted verbatim from AppContainer. The container keeps the same
 * property declarations in the same position (`engine` is built by
 * [buildEngine] in EngineWiring.kt, then `runManager`, then
 * `cacheKeepalive`, then the callback init), so construction and
 * wiring order are unchanged: the session/fork/copy prefix-snapshot
 * callbacks, the keepalive cancel/diagnostic/schedule hooks, the
 * activity-event sink, and the foreground recovery/migration calls
 * are installed in exactly the original statement order, at exactly
 * the original point in container construction. Every argument and
 * lambda resolves the same container members at the same time as
 * before. No prompt, tool, schema, wire, settings, or cache-prefix
 * change: keepalive timing/budget policy lives in
 * CacheKeepaliveManager and is untouched.
 */

internal fun AppContainer.buildRunManager(): com.androidharness.app.agent.RunManager {
    return com.androidharness.app.agent.RunManager(
        context = appContext,
        engine = engine,
        sessions = sessions,
        checkpoints = checkpoints,
        workspace = workspace,
        linuxEnv = linuxEnv,
        settings = settings,
        todoStore = todoStore,
        providers = providers,
        mcp = mcp,
        repoMap = repoMap,
        chatModels = chatModels,
        canRun = runtimePolicy::canRun,
    )
}

internal fun AppContainer.buildCacheKeepalive(): com.androidharness.app.agent.CacheKeepaliveManager {
    return com.androidharness.app.agent.CacheKeepaliveManager(appContext, this)
}

internal fun AppContainer.wireEngineRunCallbacks() {
    // Deleting a chat also cancels its cache keepalive: cancel()
    // cancels the WorkManager job and purges the stored exact
    // prefix, so deleted content is never replayed to Meta (or
    // billed) in the background and does not linger on disk.
    sessions.onSessionsDeleted = { ids ->
        ids.forEach {
            engine.invalidateFrozenSystem(it)
            engine.sideContexts.clear(it)
            cacheKeepalive.cancel("session deleted", it)
        }
    }
    // Truncating/clearing/replacing history while the chat survives
    // gets the same purge: the stored exact prefix and side context
    // still contain the deleted tail, and the ping existence guard
    // cannot catch it because the session still exists. The frozen
    // system/tool snapshots are deliberately kept: truncation does
    // not change those bytes, and invalidating them would cold-start
    // the edit-and-resend cache.
    sessions.onSessionHistoryTruncated = { sessionId ->
        engine.sideContexts.clear(sessionId)
        cacheKeepalive.cancel("history truncated", sessionId)
    }
    sessions.onSessionForked = { from, to -> engine.copyPrefixSnapshots(from, to) }
    chatBackup.onChatCopied = { from, to -> engine.copyPrefixSnapshots(from, to) }
    runManager.cacheKeepaliveCancel = { reason, sessionId -> cacheKeepalive.cancel(reason, sessionId) }
    engine.cacheKeepaliveDiagnostic = cacheKeepalive::diagnosticDetail
    engine.activityEventSink = runManager::handleActivityEvent
    runCatching { cacheKeepalive.recoverOnForeground() }
    runCatching { dailyBackup.migrateOnForeground() }
    runManager.cacheKeepaliveSchedule = { sessionId, config, inputTokens ->
        cacheKeepalive.scheduleAfterMainTurn(sessionId, config, inputTokens)
    }
}
