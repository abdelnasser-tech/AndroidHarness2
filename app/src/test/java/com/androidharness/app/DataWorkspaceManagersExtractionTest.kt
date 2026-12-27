package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the data/workspace-managers god-object slice: the
 * image/session/memory/chat-model/backup/snippet construction and
 * the SSH/workspace/file-history/checkpoint construction live in
 * DataWorkspaceManagers.kt as AppContainer extensions, the container
 * keeps every declaration at its exact former position and only
 * delegates, the three backup managers stay lazy, and the
 * construction arguments moved verbatim — no construction-order,
 * prompt, tool, schema, settings, or cache-prefix change may ride
 * along with the extraction.
 */
class DataWorkspaceManagersExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val images = buildImages()",
            "val imageText by lazy { buildImageText() }",
            "val sessions = buildSessions()",
            "val memory = buildMemory()",
            "val chatModels = buildChatModels()",
            "val chatBackup by lazy { buildChatBackup() }",
            "val fullBackup by lazy { buildFullBackup() }",
            "val dailyBackup by lazy { buildDailyBackup() }",
            "val snippets by lazy { buildSnippets() }",
            "val sshConnections = buildSshConnections()",
            "val workspace = buildWorkspace()",
            "val fileHistory = buildFileHistory()",
            "val checkpoints = buildCheckpoints()",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration order inside the clusters is unchanged.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // The clusters still sit after db and before todoStore, with
        // the chat-agent delegates between chatModels and chatBackup.
        assertTrue(positions.first() > app.indexOf("internal val db = buildAppDatabase()"))
        assertTrue(positions.last() < app.indexOf("val todoStore"))
        assertTrue(app.indexOf("val chatModels") < app.indexOf("suspend fun startChatAgent"))
        assertTrue(app.indexOf("internal suspend fun canRecallChat") < app.indexOf("val chatBackup"))
        // The construction expressions themselves left the container.
        assertFalse(app.contains("ImageStore(appContext)"))
        assertFalse(app.contains("ImageText(images)"))
        assertFalse(app.contains("SessionRepository(db, images)"))
        assertFalse(app.contains("MemoryRepository(db, settings)"))
        assertFalse(app.contains("ChatModelRepository(settings, providers, sessions)"))
        assertFalse(app.contains("ChatBackupManager(db, appContext, workspace)"))
        assertFalse(app.contains("FullBackup(this)"))
        assertFalse(app.contains("DailyBackupManager(appContext, chatBackup"))
        assertFalse(app.contains("SnippetRepository(db.dao())"))
        assertFalse(app.contains("SshConnections(keys)"))
        assertFalse(app.contains("WorkspaceManager(appContext, db.dao(), sshConnections)"))
        assertFalse(app.contains("WorkspaceFileHistory(java.io.File"))
        assertFalse(app.contains("CheckpointStore(db.dao(), fileHistory)"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("DataWorkspaceManagers.kt")
        val expected = listOf(
            "internal fun AppContainer.buildImages() = ImageStore(appContext)",
            "internal fun AppContainer.buildImageText()",
            "com.androidharness.app.data.ImageText(images)",
            "internal fun AppContainer.buildSessions() = SessionRepository(db, images)",
            "internal fun AppContainer.buildMemory()",
            "com.androidharness.app.data.MemoryRepository(db, settings)",
            "internal fun AppContainer.buildChatModels()",
            "com.androidharness.app.data.ChatModelRepository(settings, providers, sessions)",
            "internal fun AppContainer.buildChatBackup()",
            "ChatBackupManager(db, appContext, workspace)",
            "internal fun AppContainer.buildFullBackup() = FullBackup(this)",
            "internal fun AppContainer.buildDailyBackup()",
            "DailyBackupManager(appContext, chatBackup, containerProvider = { this })",
            "internal fun AppContainer.buildSnippets()",
            "com.androidharness.app.data.SnippetRepository(db.dao())",
            "internal fun AppContainer.buildSshConnections()",
            "com.androidharness.app.workspace.SshConnections(keys)",
            "internal fun AppContainer.buildWorkspace()",
            "WorkspaceManager(appContext, db.dao(), sshConnections)",
            "internal fun AppContainer.buildFileHistory()",
            "com.androidharness.app.data.WorkspaceFileHistory(java.io.File(appContext.filesDir, \"workspace-file-history\"))",
            "internal fun AppContainer.buildCheckpoints() = CheckpointStore(db.dao(), fileHistory)",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
