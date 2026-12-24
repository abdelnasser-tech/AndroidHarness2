package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the updates/sync god-object slice: the todo store,
 * repo-map cache, fetch client, update manager, lazy sync/FTP-share
 * managers, and background-process store construction expressions
 * live in UpdatesSyncWiring.kt as AppContainer extensions, the
 * container keeps every declaration at its exact former position and
 * only delegates, sync/ftpShare stay lazy, and the construction
 * arguments moved verbatim — no construction/lazy-order, prompt,
 * tool, schema, settings, or cache-prefix change may ride along
 * with the extraction.
 */
class UpdatesSyncExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val todoStore = buildTodoStore()",
            "val repoMap = buildRepoMap()",
            "internal val fetchClient = buildFetchClient()",
            "val updates = buildUpdates()",
            "internal val sync by lazy { buildSync() }",
            "internal val ftpShare by lazy { buildFtpShare() }",
            "val backgroundProcesses = buildBackgroundProcesses()",
            "init { wireBackgroundProcessStop() }",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration order inside both clusters is unchanged.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // todo/repoMap/fetchClient still sit after checkpoints and
        // before the environment managers.
        assertTrue(positions[0] > app.indexOf("val checkpoints"))
        assertTrue(positions[2] < app.indexOf("val linuxEnv"))
        // updates/sync/ftpShare/backgroundProcesses still sit after
        // the deploy-listener init and before projectSkillsDir.
        assertTrue(positions[3] > app.indexOf("init { installDeployListener() }"))
        assertTrue(positions[7] < app.indexOf("var projectSkillsDir"))
        // The construction expressions themselves left the container.
        assertFalse(app.contains("TodoStore(java.io.File"))
        assertFalse(app.contains("RepoMapCache()"))
        assertFalse(app.contains("OkHttpClient()"))
        assertFalse(app.contains("UpdateManager(appContext"))
        assertFalse(app.contains("SyncManager(keys"))
        assertFalse(app.contains("FtpShareManager(appContext"))
        assertFalse(app.contains("BgProcessStore("))
        assertFalse(app.contains("stopBackgroundTasks ="))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("UpdatesSyncWiring.kt")
        val expected = listOf(
            "internal fun AppContainer.buildTodoStore()",
            "TodoStore(java.io.File(appContext.filesDir, \"todos\"))",
            "internal fun AppContainer.buildRepoMap()",
            "com.androidharness.app.repomap.RepoMapCache()",
            "internal fun AppContainer.buildFetchClient() = OkHttpClient()",
            "internal fun AppContainer.buildUpdates()",
            "com.androidharness.app.data.update.UpdateManager(appContext, deviceAccess)",
            "internal fun AppContainer.buildSync()",
            "com.androidharness.app.data.transfer.SyncManager(keys, sshConnections) { fs, action ->",
            "runManager.withIdleWorkspace(fs, \"Stop running tasks in this workspace before syncing files.\", action)",
            "internal fun AppContainer.buildFtpShare()",
            "com.androidharness.app.data.transfer.FtpShareManager(appContext) { fs, action ->",
            "runManager.withIdleWorkspace(fs, \"Stop running tasks in this workspace before changing shared files.\", action)",
            "internal fun AppContainer.buildBackgroundProcesses()",
            "com.androidharness.app.data.BgProcessStore(",
            "appContext, linuxEnv, shizuku, workspaceRoot = workspace.appPrivateRoot, deviceAccess = deviceAccess,",
            "internal fun AppContainer.wireBackgroundProcessStop()",
            "deviceAccess.stopBackgroundTasks = backgroundProcesses::stopPrivilegedTasks",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
