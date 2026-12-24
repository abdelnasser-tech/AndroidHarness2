package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the engine/run-manager/cache-keepalive wiring
 * slice: construction and the callback init live in
 * EngineRunWiring.kt as AppContainer extensions, the container
 * keeps the same property declarations in the same position
 * (engine, then runManager, then cacheKeepalive, then the wiring
 * init, before the managers declared below), and the
 * behavior-bearing wiring — RunManager arguments, the
 * session/fork/copy prefix-snapshot callbacks, the keepalive
 * cancel/diagnostic/schedule hooks, the activity-event sink, and
 * the foreground recovery/migration calls in their original
 * statement order — moved verbatim. No keepalive policy, prompt,
 * tool, schema, wire, settings, or cache-prefix change may ride
 * along with the extraction.
 */
class EngineRunWiringExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesInPlace() {
        val app = source("HarnessApp.kt")
        // Same declarations, same order, same position in the
        // container: after mcp/github/routedProvider, before the
        // managers declared below that read runManager.
        val order = listOf(
            "val mcp =",
            "fun routedProvider(): com.androidharness.app.llm.LlmProvider = buildRoutedProvider()",
            "val engine: AgentEngine = buildEngine()",
            "val runManager = buildRunManager()",
            "val cacheKeepalive = buildCacheKeepalive()",
            "init { wireEngineRunCallbacks() }",
            "val githubRepositories =",
            "val automation =",
        ).map { app.indexOf(it) }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
        assertEquals(1, Regex("buildRunManager\\(\\)").findAll(app).count())
        assertEquals(1, Regex("buildCacheKeepalive\\(\\)").findAll(app).count())
        assertEquals(1, Regex("wireEngineRunCallbacks\\(\\)").findAll(app).count())
        // The wiring cluster itself is gone from the container.
        assertFalse(app.contains("agent.RunManager("))
        assertFalse(app.contains("CacheKeepaliveManager(appContext"))
        assertFalse(app.contains("onSessionsDeleted"))
        assertFalse(app.contains("onSessionForked"))
        assertFalse(app.contains("onChatCopied"))
        assertFalse(app.contains("cacheKeepaliveCancel"))
        assertFalse(app.contains("cacheKeepaliveDiagnostic"))
        assertFalse(app.contains("cacheKeepaliveSchedule"))
        assertFalse(app.contains("activityEventSink ="))
    }

    @Test
    fun movedConstructionIsVerbatimAndOrdered() {
        val moved = source("EngineRunWiring.kt")
        for (literal in listOf(
            "internal fun AppContainer.buildRunManager(): com.androidharness.app.agent.RunManager {",
            "return com.androidharness.app.agent.RunManager(",
            "internal fun AppContainer.buildCacheKeepalive(): com.androidharness.app.agent.CacheKeepaliveManager {",
            "return com.androidharness.app.agent.CacheKeepaliveManager(appContext, this)",
            "internal fun AppContainer.wireEngineRunCallbacks() {",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
        // Named-argument order is part of the wiring contract.
        val args = listOf(
            "context = appContext,",
            "engine = engine,",
            "sessions = sessions,",
            "checkpoints = checkpoints,",
            "workspace = workspace,",
            "linuxEnv = linuxEnv,",
            "settings = settings,",
            "todoStore = todoStore,",
            "providers = providers,",
            "mcp = mcp,",
            "repoMap = repoMap,",
            "chatModels = chatModels,",
            "canRun = runtimePolicy::canRun,",
        ).map { moved.indexOf(it) }
        assertTrue(args.all { it >= 0 })
        assertEquals(args.sorted(), args)
    }

    @Test
    fun movedCallbackWiringIsVerbatimAndOrdered() {
        val moved = source("EngineRunWiring.kt")
        // Statement order is the behavior: prefix-snapshot callbacks,
        // keepalive hooks, activity sink, foreground recovery and
        // backup migration, then the schedule hook.
        val statements = listOf(
            "sessions.onSessionsDeleted = { ids ->",
            "engine.invalidateFrozenSystem(it)",
            "engine.sideContexts.clear(it)",
            "cacheKeepalive.cancel(\"session deleted\", it)",
            "sessions.onSessionHistoryTruncated = { sessionId ->",
            "engine.sideContexts.clear(sessionId)",
            "cacheKeepalive.cancel(\"history truncated\", sessionId)",
            "sessions.onSessionForked = { from, to -> engine.copyPrefixSnapshots(from, to) }",
            "chatBackup.onChatCopied = { from, to -> engine.copyPrefixSnapshots(from, to) }",
            "runManager.cacheKeepaliveCancel = { reason, sessionId -> cacheKeepalive.cancel(reason, sessionId) }",
            "engine.cacheKeepaliveDiagnostic = cacheKeepalive::diagnosticDetail",
            "engine.activityEventSink = runManager::handleActivityEvent",
            "runCatching { cacheKeepalive.recoverOnForeground() }",
            "runCatching { dailyBackup.migrateOnForeground() }",
            "runManager.cacheKeepaliveSchedule = { sessionId, config, inputTokens ->",
            "cacheKeepalive.scheduleAfterMainTurn(sessionId, config, inputTokens)",
        ).map { moved.indexOf(it) }
        assertTrue(statements.all { it >= 0 })
        assertEquals(statements.sorted(), statements)
    }
}
