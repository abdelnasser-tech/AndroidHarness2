package com.androidharness.app.workspace

import com.androidharness.app.AppContainer
import com.androidharness.app.data.db.ProjectEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class ProjectDeletionPreview(
    val project: ProjectEntity,
    val chatIds: Set<String>,
    val automationIds: Set<String>,
    val blocker: String?,
)

/** Review for emptying the permanent app workspace; the row itself always stays. */
data class AppWorkspaceResetPreview(
    val project: ProjectEntity,
    val chatIds: Set<String>,
    val automationIds: Set<String>,
    val folderBytes: Long,
    val blocker: String?,
)

class ProjectDeletion(private val c: AppContainer) {
    suspend fun preview(projectId: String): ProjectDeletionPreview {
        val project = requireNotNull(c.workspace.projects.first().firstOrNull { it.id == projectId }) {
            "This project is no longer available."
        }
        val related = c.workspace.projectChats(projectId)
        val owned = related.filter { it.projectId == projectId }.map { it.id }.toSet()
        val shared = related.filter { it.projectId != projectId }
        val automations = c.automation.repository.tasks.value.filter {
            it.projectId == projectId || it.targetSessionId in owned || it.activeRun?.sessionId in owned
        }.map { it.id }.toSet()
        val blocker = when {
            project.kind == WorkspaceManager.KIND_APP -> "The app workspace cannot be deleted."
            shared.isNotEmpty() -> "Used by chats in other projects: ${shared.joinToString { it.title }}. Remove this workspace from those chats before deleting it. Chats with saved changes must keep their workspace access."
            related.any { c.runManager.isRunning(it.id) || c.runManager.hasPendingFollowUp(it.id) } ->
                "Stop running tasks in this project before deleting it."
            else -> null
        }
        return ProjectDeletionPreview(project, owned, automations, blocker)
    }

    suspend fun delete(reviewed: ProjectDeletionPreview) = withContext(Dispatchers.IO) {
        c.automation.withIdleAutomations {
            c.runManager.withIdleProject(reviewed.project.id) {
                val current = preview(reviewed.project.id)
                check(current.blocker == null) { current.blocker.orEmpty() }
                check(current.chatIds == reviewed.chatIds && current.automationIds == reviewed.automationIds &&
                    current.project.copy(lastUsedAt = 0) == reviewed.project.copy(lastUsedAt = 0)) {
                    "This project changed. Close this dialog and review deletion again."
                }
                // Complete cleanup even if navigation disposes the confirmation dialog.
                withContext(NonCancellable) {
                    // Chats go through the one deletion funnel so
                    // onSessionsDeleted cancels cache keepalive and
                    // purges each stored exact prefix (the old
                    // DAO-direct path left both armed on disk).
                    deleteOwnedChats(current.project.id, current.chatIds)
                    c.workspace.deleteProjectRowOnly(current.project.id)
                    current.automationIds.forEach(c.automation::delete)
                    c.automation.repository.detachDeletedChats(current.chatIds)
                    c.settings.removeProjectReferences(current.project.id, current.chatIds)
                }
            }
        }
    }

    /**
     * Review for "reset app workspace" (issue #106). [preview] keeps refusing the app
     * workspace, because the app always needs one; this path empties it instead.
     */
    suspend fun previewAppWorkspace(projectId: String): AppWorkspaceResetPreview {
        val project = requireNotNull(c.workspace.projects.first().firstOrNull { it.id == projectId }) {
            "This workspace is no longer available."
        }
        require(project.kind == WorkspaceManager.KIND_APP) { "Only the app workspace can be reset." }
        val related = c.workspace.projectChats(projectId)
        val owned = related.filter { it.projectId == projectId }.map { it.id }.toSet()
        val shared = related.filter { it.projectId != projectId }
        val automations = c.automation.repository.tasks.value.filter {
            it.projectId == projectId || it.targetSessionId in owned || it.activeRun?.sessionId in owned
        }.map { it.id }.toSet()
        val blocker = when {
            shared.isNotEmpty() ->
                "Other chats also use the app workspace: ${shared.joinToString { it.title }}. Remove this workspace from those chats before resetting it."
            related.any { c.runManager.isRunning(it.id) || c.runManager.hasPendingFollowUp(it.id) } ->
                "Stop running tasks in this workspace before resetting it."
            else -> null
        }
        val bytes = withContext(Dispatchers.IO) { c.workspace.appWorkspaceBytes() }
        return AppWorkspaceResetPreview(project, owned, automations, bytes, blocker)
    }

    /** Empties the app workspace once its chats and automations can be removed. */
    suspend fun resetAppWorkspace(reviewed: AppWorkspaceResetPreview) = withContext(Dispatchers.IO) {
        c.automation.withIdleAutomations {
            c.runManager.withIdleProject(reviewed.project.id) {
                val current = previewAppWorkspace(reviewed.project.id)
                check(current.blocker == null) { current.blocker.orEmpty() }
                check(current.chatIds == reviewed.chatIds && current.automationIds == reviewed.automationIds) {
                    "This workspace changed. Close this dialog and review the reset again."
                }
                // Complete cleanup even if navigation disposes the confirmation dialog.
                withContext(NonCancellable) {
                    // Same funnel as project deletion: resetting the
                    // app workspace must not leave the wiped chats'
                    // keepalive prefixes behind in noBackupFilesDir.
                    deleteOwnedChats(current.project.id, current.chatIds)
                    c.workspace.clearAppWorkspaceFolder(current.project.id)
                    current.automationIds.forEach(c.automation::delete)
                    c.automation.repository.detachDeletedChats(current.chatIds)
                    c.settings.removeProjectReferences(current.project.id, current.chatIds)
                }
            }
        }
    }

    /**
     * Deletes exactly the reviewed owned chats via
     * [com.androidharness.app.data.SessionRepository.deleteSessions],
     * re-checking ownership and the reviewed id set first (the checks
     * the removed DAO-direct deletions used to make inside their
     * transaction).
     */
    private suspend fun deleteOwnedChats(projectId: String, expectedChatIds: Set<String>) {
        val chats = c.workspace.projectChats(projectId)
        check(chats.all { it.projectId == projectId }) {
            "Chats in another project still use this workspace. Remove its access from those chats first."
        }
        check(chats.map { it.id }.toSet() == expectedChatIds) {
            "The project's chats changed. Close this dialog and review again."
        }
        c.sessions.deleteSessions(chats)
    }
}
