package com.androidharness.app.tools

import com.androidharness.app.data.FileVersion
import com.androidharness.app.data.WorkspaceFileHistory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Model-facing listing. The old bare rows forced the model to copy a
 * 36-char UUID and guess which row was restorable (deletion rows looked
 * like any other, and the 50-row cap was silent). The header now names
 * the one-call recovery (version="latest"), rows mark the latest
 * restorable version and non-restorable deletions, and truncation of
 * the list itself is stated. Pure so the wording is unit-testable.
 */
internal fun fileHistoryListing(path: String, versions: List<FileVersion>): String {
    if (versions.isEmpty()) {
        return "No saved versions for $path in this chat and workspace. " +
            "History is scoped to the exact path, this chat, and this workspace, so this can mean the path is " +
            "spelled differently, the file was never recorded here, or it belongs to another chat. " +
            "Check the parent directory with list_dir and retry file_history only with a corrected path; " +
            "do not retry the same call."
    }
    val latestRestorable = versions.firstOrNull { !it.deleted }?.id
    val shown = versions.take(50)
    val sb = StringBuilder()
    sb.append("${versions.size} saved version(s) for $path, newest first. ")
    if (latestRestorable != null) {
        sb.append("Restore the newest restorable one with file_restore(path=\"$path\", version=\"latest\"), ")
        sb.append("or pass a version id below (a unique 8+ character prefix also works).")
    } else {
        sb.append("All saved versions record deletions, so none of them can be restored.")
    }
    if (shown.size < versions.size) {
        sb.append("\nShowing the newest ${shown.size} of ${versions.size}; older versions are omitted.")
    }
    shown.forEach { v ->
        sb.append('\n').append(v.id)
            .append(" | ").append(java.time.Instant.ofEpochMilli(v.createdAt))
            .append(" | ").append(if (v.deleted) "deleted" else "${v.bytes} bytes")
            .append(" | SHA-256 ").append(v.sha256)
            .append(" | ").append(v.reason)
        when {
            v.deleted -> sb.append(" [deletion — not restorable]")
            v.id == latestRestorable -> sb.append(" [latest restorable]")
        }
    }
    return sb.toString()
}

class FileHistoryTool(private val history: WorkspaceFileHistory) : Tool {
    override val name = "file_history"
    override val description = "List saved file versions for this chat and workspace, newest first. Copies survive app restarts and undo. Use file_restore to recover a missing file or an older version; version=\"latest\" restores the newest restorable version without copying an id."
    override val parametersSchema = Schema.obj(mapOf("path" to Schema.string("Workspace-relative file path.")), listOf("path"))
    override val isReadOnly = true
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val sid = ctx.sessionId ?: throw ToolFailure("Open a chat to inspect file history")
        val path = args["path"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ToolFailure("Missing required argument: path (the workspace-relative file path whose saved versions you want)")
        return ToolResult(true, fileHistoryListing(path, history.versions(sid, ctx.workspace, path)))
    }
}

class FileRestoreTool(private val history: WorkspaceFileHistory) : Tool {
    override val name = "file_restore"
    override val description = "Recover a saved version from file_history. version=\"latest\" restores the newest restorable version; a full id or unique 8+ character prefix selects an older one. Restores missing files by default. To overwrite an existing file, call file_info first and supply its sha256 line as expected_sha256; the current version is backed up before replacement."
    override val parametersSchema = Schema.obj(mapOf(
        "path" to Schema.string("Workspace-relative file path."),
        "version" to Schema.string("\"latest\", or a version id (or unique 8+ character prefix) returned by file_history for this path."),
        "expected_sha256" to Schema.string("Current file SHA-256 from file_info, or missing (default) when the file does not exist."),
    ), listOf("path", "version"))
    override val isReadOnly = false
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val sid = ctx.sessionId ?: throw ToolFailure("Open a chat to recover a file")
        val path = args["path"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ToolFailure("Missing required argument: path (the workspace-relative file path to restore)")
        val version = args["version"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ToolFailure("Missing required argument: version (use \"latest\" for the newest restorable version, or an id from file_history)")
        val restored = history.restore(sid, ctx.workspace, path, version,
            args["expected_sha256"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: "missing")
        return ToolResult(true, "Restored $path from version ${restored.id} " +
            "(${java.time.Instant.ofEpochMilli(restored.createdAt)}, ${restored.bytes} bytes; SHA-256 ${restored.sha256}). " +
            "Any previous current version was backed up first; call file_history to see it.")
    }
}
