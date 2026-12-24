package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the skills/browser/ToolRegistry god-object slice:
 * construction lives in ToolRegistryWiring.kt as AppContainer
 * extensions, the container keeps the same property declarations in
 * the same position (construction order unchanged), every provider
 * lambda resolves the same members at call time, and the
 * ToolRegistry.default tool order — part of the frozen cache
 * prefix — is pinned constructor by constructor. No tool set,
 * order, schema, or provider-capture change may ride along with
 * the extraction.
 */
class ToolRegistryWiringExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesInPlace() {
        val app = source("HarnessApp.kt")
        // Same declarations, same order, same position in the
        // container: skills, then browser, then registry, after the
        // search/caveman state they read and before mcp/engine.
        val order = listOf(
            "internal val cavemanSettings",
            "val skills = buildSkillStore()",
            "val browser = buildBrowserController()",
            "val registry = buildToolRegistry()",
            "val mcp =",
            "val engine: AgentEngine = buildEngine()",
        ).map { app.indexOf(it) }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
        // The construction cluster itself is gone from the container.
        assertFalse(app.contains("ToolRegistry.default("))
        assertFalse(app.contains("skills.SkillStore("))
        assertFalse(app.contains("BrowserController(appContext"))
        assertFalse(app.contains("AutomationToolHost("))
    }

    @Test
    fun movedWiringIsVerbatimAndOrdered() {
        val moved = source("ToolRegistryWiring.kt")
        for (literal in listOf(
            "internal fun AppContainer.buildSkillStore()",
            "internal fun AppContainer.buildBrowserController()",
            "internal fun AppContainer.buildToolRegistry(): ToolRegistry",
            "bundled = com.androidharness.app.skills.SkillAssets.load(appContext.assets)",
            "userDir = java.io.File(appContext.filesDir, \"skills\").apply { mkdirs() }",
            "projectDir = { projectSkillsDir }",
            "disabled = { disabledSkills.get() }",
            "if (cavemanSettings.get().cavemanInstalled) com.androidharness.app.caveman.CavemanPolicy.skills else emptyMap()",
            "return com.androidharness.app.browser.BrowserController(appContext, images)",
            "fetchClient, todoStore, backgroundProcesses, linuxEnv, shizuku, shellRouter, skills, codeGraph,",
            "searchApi = { searchApiConfig },",
            "searchApiRefresh = ::resolveSearchApiConfig,",
            "searchSetup = { searchSetup },",
            "searchSetupRefresh = ::resolveSearchSetup,",
            "artifactLoader = sessions::artifacts,",
            "toolOutputLoader = sessions::toolOutput,",
            "pullRequests = { githubRepositories },",
            "sessionMessages = { sessions.messages(it) },",
            "capabilityReport = { sessionId, workspace -> capabilitySnapshot(sessionId, workspace).render() },",
            "val project = session?.projectId?.let { db.dao().project(it) }",
            "val provider = runManager.controls.flow(sid).value.provider",
            "manager = { automation },",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
        // Named-argument order is part of the wiring contract.
        val args = listOf(
            "imageStore = images,",
            "browserController = browser,",
            "searchApi = { searchApiConfig },",
            "searchApiRefresh = ::resolveSearchApiConfig,",
            "searchSetup = { searchSetup },",
            "searchSetupRefresh = ::resolveSearchSetup,",
            "artifactLoader = sessions::artifacts,",
            "toolOutputLoader = sessions::toolOutput,",
            "fileHistory = fileHistory,",
            "memory = memory,",
            "dhizuku = dhizuku,",
            "deviceAccess = deviceAccess,",
            "pullRequests = { githubRepositories },",
            "sessionMessages = { sessions.messages(it) },",
            "appSettings = settings,",
            "plugins = pluginManager,",
            "capabilityReport =",
            "automations = com.androidharness.app.tools.AutomationToolHost(",
        ).map { moved.indexOf(it) }
        assertTrue(args.all { it >= 0 })
        assertEquals(args.sorted(), args)
    }

    @Test
    fun defaultToolOrderIsPinned() {
        // Tool order feeds the frozen tool-schema prefix; pin the
        // ToolRegistry.default construction sequence so a reorder
        // fails here instead of silently re-billing every chat.
        val tools = source("tools/Tool.kt")
        val sequence = listOf(
            "ListDirTool()", "ReadFileTool()", "FileInfoTool()",
            "WriteFileTool()", "EditFileTool()", "MultiEditTool()",
            "ApplyPatchTool()", "SearchFilesTool()", "GrepTool()",
            "ShellTool(linuxEnv, shellRouter)",
            "ShellBackgroundTool(bgStore, linuxEnv, shellRouter)",
            "EnvStatusTool(shizuku, linuxEnv, shellRouter, capabilityReport)",
            "DoctorTool(linuxEnv, shizuku, shellRouter, httpClient)",
            "ReadLogcatTool(shizuku, router = shellRouter)",
            "PkgInstallTool(linuxEnv)", "AndroidSdkInstallTool(linuxEnv)",
            "PkgSearchTool(linuxEnv)", "PkgListTool(linuxEnv)",
            "BgListTool(bgStore)", "BgKillTool(bgStore)",
            "GitStatusTool(shellRouter, linuxEnv)",
            "GitDiffTool(shellRouter, linuxEnv)",
            "GitLogTool(shellRouter, linuxEnv)",
            "GitShowTool(shellRouter, linuxEnv)",
            "GitCommitTool(shellRouter, linuxEnv)",
            "GitBranchTool(shellRouter, linuxEnv)",
            "GitBranchManageTool(shellRouter, linuxEnv)",
            "GitCheckoutTool(shellRouter, linuxEnv)",
            "GitPushTool(shellRouter, linuxEnv)",
            "GitPullTool(shellRouter, linuxEnv)",
            "CreateDirTool()", "DeleteFileTool()", "MoveFileTool()",
            "WebFetchTool(httpClient, searchApi = searchApi, refreshApi = searchApiRefresh,",
            "WebSearchTool(httpClient, searchApi, refreshApi = searchApiRefresh,",
            "HttpRequestTool(httpClient, githubToken = { linuxEnv.githubToken() })",
            "AskUserTool()", "StorageAccessTool { shellRouter.isAllFilesAccess() }",
            "VisualGuideTool()", "TaskTool()",
            "MemoryWriteTool()", "MemoryReadTool()", "MemorySearchTool()",
            "TodoWriteTool(todoStore)", "SkillViewTool(skills)",
            "SkillsListTool(skills)", "SkillManageTool(skills)",
            "CodeGraphExploreTool(codeGraph)", "CodeGraphNodeTool(codeGraph)",
            "CodeGraphImpactTool(codeGraph)", "CodeGraphAffectedTool(codeGraph)",
            "CodeGraphSyncTool(codeGraph)",
            "AppSettingsFindTool(skillNames, read)",
            "AppSettingsChangeTool(appSettings, skillNames, read)",
            "AppPluginsTool(plugins, read)",
            "AutomationCreateTool(automations)",
            "AutomationListTool(automations)",
            "AutomationManageTool(automations)",
            "DeviceOwnerShellTool(dhizuku, deviceAccess)",
            "CopyProtectedFileTool(shellRouter)",
            "GitHubCreatePullRequestTool(pullRequests, sessionMessages)",
            "CreateArtifactTool(artifactLoader)",
            "ReadArtifactTool(artifactLoader)",
            "ReadToolOutputTool(toolOutputLoader)",
            "FileHistoryTool(fileHistory)", "FileRestoreTool(fileHistory)",
            "RememberTool(memory)", "RecallTool(memory)",
            "ReadImageTool(imageStore)",
            "BrowserNavigateTool(browserController)",
            "BrowserClickTool(browserController)",
            "BrowserTypeTool(browserController)",
            "BrowserScrollTool(browserController)",
            "BrowserEvalTool(browserController)",
            "BrowserGetDomTool(browserController)",
            "BrowserGetLogsTool(browserController)",
            "BrowserScreenshotTool(browserController)",
            "BrowserWaitForTool(browserController)",
            "BrowserBackTool(browserController)",
            "BrowserForwardTool(browserController)",
            "BrowserRefreshTool(browserController)",
            "BrowserGetUrlTool(browserController)",
            "BrowserOpenExternalTool(browserController)",
        ).map { tools.indexOf(it) }
        assertTrue(sequence.all { it >= 0 })
        assertEquals(sequence.sorted(), sequence)
        assertEquals(sequence.distinct().size, sequence.size)
    }
}
