package com.androidharness.app

import com.androidharness.app.tools.ToolRegistry

/**
 * God-object slice: skills/browser/ToolRegistry construction extracted
 * verbatim from AppContainer. The container keeps the same property
 * declarations in the same position (`skills`, `browser`, `registry`
 * are built here at exactly the point they were built inline), so
 * construction order is unchanged. Every provider lambda captures the
 * container receiver and resolves the same members at call time as
 * before — including the below-declared `githubRepositories`,
 * `runManager`, and `automation`, which were already resolved per
 * call after construction. The tool set, order, and schemas come
 * from [ToolRegistry.default] untouched, so the frozen cache prefix
 * is byte-identical.
 */

internal fun AppContainer.buildSkillStore(): com.androidharness.app.skills.SkillStore {
    return com.androidharness.app.skills.SkillStore(
        bundled = com.androidharness.app.skills.SkillAssets.load(appContext.assets),
        userDir = java.io.File(appContext.filesDir, "skills").apply { mkdirs() },
        projectDir = { projectSkillsDir },
        disabled = { disabledSkills.get() },
        optionalBundled = {
            if (cavemanSettings.get().cavemanInstalled) com.androidharness.app.caveman.CavemanPolicy.skills else emptyMap()
        },
    )
}

internal fun AppContainer.buildBrowserController(): com.androidharness.app.browser.BrowserController {
    return com.androidharness.app.browser.BrowserController(appContext, images)
}

internal fun AppContainer.buildToolRegistry(): ToolRegistry {
    return ToolRegistry.default(
        fetchClient, todoStore, backgroundProcesses, linuxEnv, shizuku, shellRouter, skills, codeGraph,
        imageStore = images,
        browserController = browser,
        searchApi = { searchApiConfig },
        searchApiRefresh = ::resolveSearchApiConfig,
        searchSetup = { searchSetup },
        searchSetupRefresh = ::resolveSearchSetup,
        artifactLoader = sessions::artifacts,
        toolOutputLoader = sessions::toolOutput,
        fileHistory = fileHistory,
        memory = memory,
        dhizuku = dhizuku,
        deviceAccess = deviceAccess,
        // Declared below; resolved on each call, after construction.
        pullRequests = { githubRepositories },
        sessionMessages = { sessions.messages(it) },
        appSettings = settings,
        plugins = pluginManager,
        capabilityReport = { sessionId, workspace -> capabilitySnapshot(sessionId, workspace).render() },
        appContext = appContext,
        // Declared below; resolved on each call, after construction.
        automations = com.androidharness.app.tools.AutomationToolHost(
            target = { sid ->
                val session = sessions.session(sid)
                val project = session?.projectId?.let { db.dao().project(it) }
                if (project == null) null else {
                    val provider = runManager.controls.flow(sid).value.provider
                    com.androidharness.app.tools.AutomationTarget(project.id, project.name, provider?.id, provider?.model)
                }
            },
            manager = { automation },
        ),
    )
}
