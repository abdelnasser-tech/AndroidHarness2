package com.androidharness.app

import com.androidharness.app.data.ChatBackupManager
import com.androidharness.app.data.CheckpointStore
import com.androidharness.app.data.DailyBackupManager
import com.androidharness.app.data.FullBackup
import com.androidharness.app.data.ImageStore
import com.androidharness.app.data.SessionRepository
import com.androidharness.app.workspace.WorkspaceManager

/**
 * Data/workspace manager construction extracted from [AppContainer]
 * (god-object slice): the image store and on-device image text
 * reader, the session/memory/chat-model repositories, the lazy
 * chat/full/daily backup managers, the snippet repository, and the
 * SSH connections, workspace manager, workspace file history, and
 * checkpoint store. The Room database itself already delegates to
 * AppDatabaseBuilder.kt. The container keeps each declaration at its
 * exact former position (after screenshotPolicy/db, before
 * todoStore) and only delegates here, so construction order is
 * identical by construction: every eager builder reads only members
 * declared earlier in the container (appContext, keys, settings,
 * providers, db, and the managers above it in this chain), exactly
 * as the inline initializers did. The three backup managers stay
 * lazy in the container, so they still build on first access rather
 * than during container construction — in particular chatBackup
 * still reads the later-declared workspace only when first touched,
 * and the daily-backup container provider still returns the
 * container itself. No prompt, tool, schema, settings, or
 * cache-prefix change.
 */

/** Delegates from [AppContainer.images]; see there for position. */
internal fun AppContainer.buildImages() = ImageStore(appContext)

/** Delegates from [AppContainer.imageText]; see there for position. */
internal fun AppContainer.buildImageText() =
    com.androidharness.app.data.ImageText(images)

/** Delegates from [AppContainer.sessions]; see there for position. */
internal fun AppContainer.buildSessions() = SessionRepository(db, images)

/** Delegates from [AppContainer.memory]; see there for position. */
internal fun AppContainer.buildMemory() =
    com.androidharness.app.data.MemoryRepository(db, settings)

/** Delegates from [AppContainer.chatModels]; see there for position. */
internal fun AppContainer.buildChatModels() =
    com.androidharness.app.data.ChatModelRepository(settings, providers, sessions)

/** Delegates from [AppContainer.chatBackup]; still lazy there. */
internal fun AppContainer.buildChatBackup() =
    ChatBackupManager(db, appContext, workspace)

/** Delegates from [AppContainer.fullBackup]; still lazy there. */
internal fun AppContainer.buildFullBackup() = FullBackup(this)

/** Delegates from [AppContainer.dailyBackup]; still lazy there. */
internal fun AppContainer.buildDailyBackup() =
    DailyBackupManager(appContext, chatBackup, containerProvider = { this })

/** Delegates from [AppContainer.snippets]; see there for position. */
internal fun AppContainer.buildSnippets() =
    com.androidharness.app.data.SnippetRepository(db.dao())

/** Delegates from [AppContainer.sshConnections]; see there for position. */
internal fun AppContainer.buildSshConnections() =
    com.androidharness.app.workspace.SshConnections(keys)

/** Delegates from [AppContainer.workspace]; see there for position. */
internal fun AppContainer.buildWorkspace() =
    WorkspaceManager(appContext, db.dao(), sshConnections)

/** Delegates from [AppContainer.fileHistory]; see there for position. */
internal fun AppContainer.buildFileHistory() =
    com.androidharness.app.data.WorkspaceFileHistory(java.io.File(appContext.filesDir, "workspace-file-history"))

/** Delegates from [AppContainer.checkpoints]; see there for position. */
internal fun AppContainer.buildCheckpoints() = CheckpointStore(db.dao(), fileHistory)
