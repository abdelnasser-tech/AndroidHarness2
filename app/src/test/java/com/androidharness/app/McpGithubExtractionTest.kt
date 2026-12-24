package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the mcp/github + search/skills/browser/registry
 * god-object slice: the last inline constructions in those
 * declaration blocks (search resolver, caveman settings holder, MCP
 * manager, GitHub auth) live in McpGithubWiring.kt as AppContainer
 * extensions, the container keeps every declaration at its exact
 * former position and only delegates, and the construction
 * arguments moved verbatim — no construction-order, prompt, tool,
 * schema, settings, or cache-prefix change may ride along with the
 * extraction. The skills/browser/registry and engine/runManager
 * delegates (ToolRegistryWiring.kt / EngineWiring.kt /
 * EngineRunWiring.kt) are pinned in place between them.
 */
class McpGithubExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "internal val search = buildSearchSetupResolver()",
            "get() = search.setup",
            "get() = search.apiConfig",
            "internal val cavemanSettings = buildCavemanSettings()",
            "val skills = buildSkillStore()",
            "val browser = buildBrowserController()",
            "val registry = buildToolRegistry()",
            "val mcp = buildMcpManager()",
            "val github = buildGitHubAuth()",
            "fun routedProvider(): com.androidharness.app.llm.LlmProvider = buildRoutedProvider()",
            "val engine: AgentEngine = buildEngine()",
            "val runManager = buildRunManager()",
            "val cacheKeepalive = buildCacheKeepalive()",
            "init { wireEngineRunCallbacks() }",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration order across both blocks is unchanged.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // The search block still sits after the background-process
        // stop wiring and before the late managers.
        assertTrue(positions[0] > app.indexOf("init { wireBackgroundProcessStop() }"))
        assertTrue(positions[13] < app.indexOf("val githubRepositories ="))
        // Each new builder is called exactly once in the container.
        for (builder in listOf(
            "buildSearchSetupResolver()", "buildCavemanSettings()",
            "buildMcpManager()", "buildGitHubAuth()",
        )) {
            assertEquals(builder, 1, app.split(builder).size - 1)
        }
        // The construction expressions themselves left the container.
        assertFalse(app.contains("SearchSetupResolver(keys, settings)"))
        assertFalse(app.contains("AtomicReference(com.androidharness.app.data.AppSettings())"))
        assertFalse(app.contains("McpManager(appContext"))
        assertFalse(app.contains("GitHubAuth(BuildConfig"))
        assertFalse(app.contains("keys::githubCredential"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("McpGithubWiring.kt")
        val expected = listOf(
            "internal fun AppContainer.buildSearchSetupResolver(): SearchSetupResolver",
            "return SearchSetupResolver(keys, settings)",
            "internal fun AppContainer.buildCavemanSettings(): AtomicReference<com.androidharness.app.data.AppSettings>",
            "return AtomicReference(com.androidharness.app.data.AppSettings())",
            "internal fun AppContainer.buildMcpManager(): com.androidharness.app.tools.mcp.McpManager",
            "return com.androidharness.app.tools.mcp.McpManager(appContext, linuxEnv, keys, codeGraph, configuration, jadx, jadxEnabled = { jadxMcpEnabled.get() })",
            "internal fun AppContainer.buildGitHubAuth(): com.androidharness.app.github.GitHubAuth",
            "return com.androidharness.app.github.GitHubAuth(BuildConfig.GITHUB_CLIENT_ID,",
            "keys::githubCredential, keys::putGitHubCredential, { refreshGitHubAuth() })",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
