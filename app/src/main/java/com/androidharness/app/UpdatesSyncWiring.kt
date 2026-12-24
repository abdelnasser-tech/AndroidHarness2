package com.androidharness.app

import com.androidharness.app.agent.TodoStore
import okhttp3.OkHttpClient

/**
 * God-object slice: the todo/repo-map/fetch-client declarations and
 * the updates/sync/FTP-share/background-process declarations
 * extracted verbatim from AppContainer. The container keeps the same
 * property declarations in the same positions (todoStore/repoMap/
 * fetchClient after checkpoints, before the environment managers;
 * updates/sync/ftpShare/backgroundProcesses after the deploy-listener
 * init, before projectSkillsDir) and only delegates, so construction
 * order is unchanged: every builder reads only earlier-declared
 * members (appContext, keys, sshConnections, linuxEnv, shizuku,
 * workspace, deviceAccess). `sync` and `ftpShare` stay lazy — the
 * delegate only moves the construction expression inside the same
 * lazy block, so they still build on first access, never during
 * container construction, and their idle-workspace guard lambdas
 * capture the container and resolve runManager at call time exactly
 * as inline. The background-process stop wiring keeps its init
 * position right after backgroundProcesses. No prompt, tool,
 * schema, wire, settings, or cache-prefix change.
 */

/** Delegates from [AppContainer.todoStore]; see there for position. */
internal fun AppContainer.buildTodoStore() =
    TodoStore(java.io.File(appContext.filesDir, "todos"))

/** Delegates from [AppContainer.repoMap]; see there for position. */
internal fun AppContainer.buildRepoMap() =
    com.androidharness.app.repomap.RepoMapCache()

/** Delegates from [AppContainer.fetchClient]; see there for position. */
internal fun AppContainer.buildFetchClient() = OkHttpClient()

/** Delegates from [AppContainer.updates]; see there for position. */
internal fun AppContainer.buildUpdates() =
    com.androidharness.app.data.update.UpdateManager(appContext, deviceAccess)

/** Delegates from [AppContainer.sync]; still lazy, see there. */
internal fun AppContainer.buildSync() =
    com.androidharness.app.data.transfer.SyncManager(keys, sshConnections) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before syncing files.", action)
    }

/** Delegates from [AppContainer.ftpShare]; still lazy, see there. */
internal fun AppContainer.buildFtpShare() =
    com.androidharness.app.data.transfer.FtpShareManager(appContext) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before changing shared files.", action)
    }

/** Delegates from [AppContainer.backgroundProcesses]; see there for position. */
internal fun AppContainer.buildBackgroundProcesses() =
    com.androidharness.app.data.BgProcessStore(
        appContext, linuxEnv, shizuku, workspaceRoot = workspace.appPrivateRoot, deviceAccess = deviceAccess,
    )

/** Delegates from the AppContainer init right after backgroundProcesses. */
internal fun AppContainer.wireBackgroundProcessStop() {
    deviceAccess.stopBackgroundTasks = backgroundProcesses::stopPrivilegedTasks
}
