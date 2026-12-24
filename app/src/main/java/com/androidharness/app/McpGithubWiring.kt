package com.androidharness.app

import java.util.concurrent.atomic.AtomicReference

/**
 * God-object slice: the last inline constructions in the
 * search/skills/browser/registry and mcp/github/engine/runManager
 * declaration blocks extracted verbatim from AppContainer. The
 * container keeps every declaration at its exact former position —
 * `search` (with its setup/apiConfig getters and resolve delegates),
 * `cavemanSettings`, then the `skills`/`browser`/`registry`
 * delegates to ToolRegistryWiring.kt, `capabilitySnapshot`, `mcp`,
 * `github`, the `routedProvider()` delegate, `engine`, and
 * `runManager` — and only delegates, so construction order is
 * identical by construction. Every lambda captures the container
 * receiver and resolves the same members at call time as before:
 * the MCP JADX-enabled check reads `jadxMcpEnabled` per call, and
 * the GitHub token-change callback still runs `refreshGitHubAuth()`
 * on the container. Tool set, order, and schemas come from
 * ToolRegistry.default untouched, so the frozen cache prefix is
 * byte-identical. No prompt, tool, schema, wire, settings, or
 * cache-prefix change.
 */

internal fun AppContainer.buildSearchSetupResolver(): SearchSetupResolver {
    return SearchSetupResolver(keys, settings)
}

internal fun AppContainer.buildCavemanSettings(): AtomicReference<com.androidharness.app.data.AppSettings> {
    return AtomicReference(com.androidharness.app.data.AppSettings())
}

internal fun AppContainer.buildMcpManager(): com.androidharness.app.tools.mcp.McpManager {
    return com.androidharness.app.tools.mcp.McpManager(appContext, linuxEnv, keys, codeGraph, configuration, jadx, jadxEnabled = { jadxMcpEnabled.get() })
}

internal fun AppContainer.buildGitHubAuth(): com.androidharness.app.github.GitHubAuth {
    return com.androidharness.app.github.GitHubAuth(BuildConfig.GITHUB_CLIENT_ID,
        keys::githubCredential, keys::putGitHubCredential, { refreshGitHubAuth() })
}
