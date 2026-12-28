package com.androidharness.app.tools

import com.androidharness.app.data.env.ProtectedPaths
import com.androidharness.app.data.env.ShellTierRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Binary-safe copy of a protected file or folder (another app's private
 * data, /data/system, ...) into the workspace, run through the root route
 * the engine pins for this tool. File tools run as the app UID and cannot
 * read those paths; parsing a database or ObjectBox store in place also
 * fails, so the workflow is copy out first, then parse the copy with
 * workspace tools. The copy is chowned back to the app UID so the result
 * is readable without root. Approvals: not read-only, so risky-confirm
 * modes ask, and the phone-control gate classifies the underlying root
 * command as control (reading another app's data), never a free read.
 */
class CopyProtectedFileTool(private val router: ShellTierRouter) : Tool {
    override val name = NAME
    override val description =
        "Copy a protected file or folder (another app's private data such as /data/data/<pkg>/..., " +
        "/data/user/0/<pkg>/..., or /data/system/...) into the workspace, binary-safe, through the root route. " +
        "Use this before parsing a database or store that lives in another app's private data; file tools run as " +
        "the app UID and cannot read it in place. Requires root ready and allowed; never uses su."
    override val parametersSchema = Schema.obj(
        mapOf(
            "source" to Schema.string("Absolute protected device path to copy from."),
            "destination" to Schema.string("Destination path relative to the workspace root. Parent folders are created."),
            "overwrite" to Schema.boolean("Replace an existing destination. Default false; refuses to clobber."),
        ),
        required = listOf("source", "destination"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val source = args["source"]?.jsonPrimitive?.content?.trim()
                ?: throw ToolFailure("Missing required argument: source")
            val destination = args["destination"]?.jsonPrimitive?.content?.trim()
                ?: throw ToolFailure("Missing required argument: destination")
            val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
            validateSource(source)
            val root = ctx.workspace.shellRoot
                ?: throw ToolFailure("This workspace has no real filesystem path, so a protected copy cannot land here. Switch to a device folder or the app workspace.")
            val dest = resolveDestination(root, destination)
            if (dest.exists() && !overwrite) {
                throw ToolFailure("Destination already exists: $destination. Pass overwrite=true to replace it, or choose another destination.")
            }
            dest.parentFile?.mkdirs()
            val appUid = android.os.Process.myUid()
            val command = copyCommand(source, dest.path, appUid, overwrite && dest.exists())
            val res = router.run(command, root, 600_000, 20_000)
            if (res.exitCode != 0 || !dest.exists()) {
                val detail = (res.rawStderr.ifBlank { res.rawOutput }).trim().take(500)
                throw ToolFailure(
                    "Protected copy failed (exit ${res.exitCode})" +
                        (res.note?.let { ": $it" } ?: "") +
                        (if (detail.isNotEmpty()) ": $detail" else "") +
                        ". Root must be connected and allowed for this project/chat; check env_status for the exact unlock step.",
                )
            }
            if (!dest.canRead()) {
                throw ToolFailure("Copied to $destination but the app UID still cannot read it; the source mode may exclude the owner. Retry, or copy a narrower path.")
            }
            val bytes = if (dest.isDirectory) dest.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                else dest.length() + listOf("-wal", "-shm").sumOf { suffix ->
                    File(dest.path + suffix).takeIf { it.isFile }?.length() ?: 0L
                }
            val resolved = resolvedSource(source, res.rawOutput)
            val namespaceNote = if (resolved != source)
                " Resolved through init mount namespace (user 0 scope only): $resolved (direct path failed; namespace route unlocked it)."
            else ""
            val sidecarNote = sidecarReport(source, res.rawOutput)
            ToolResult(true, "Copied $source -> $destination ($bytes bytes, binary-safe).$namespaceNote$sidecarNote Parse the workspace copy; the original was not modified.")
        }

    companion object {
        const val NAME = "copy_protected_file"

        fun validateSource(source: String) {
            require(source.startsWith("/")) { "source must be an absolute device path" }
            require(!source.contains('\u0000') && !source.contains('\n')) { "source contains illegal characters" }
            require(ProtectedPaths.isProtected(source)) {
                "source is not a protected path; use ordinary file tools or shell for workspace and shared-storage paths"
            }
        }

        fun resolveDestination(root: File, destination: String): File {
            require(destination.isNotBlank() && !destination.startsWith("/")) {
                "destination must be relative to the workspace root"
            }
            val canonicalRoot = root.canonicalFile
            val dest = File(canonicalRoot, destination).canonicalFile
            require(dest.path != canonicalRoot.path && dest.toPath().startsWith(canonicalRoot.toPath())) {
                "destination escapes the workspace"
            }
            return dest
        }

        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        /**
         * Candidate sources in order. /data/data/<pkg> is a symlink farm
         * that some root mount namespaces cannot traverse; init's
         * namespace at /proc/1/root/data/user/0/<pkg> is the proven route.
         * Explicit user 0 scope only: other Android users get no
         * namespace fallback from this tool.
         */
        fun candidateSources(source: String): List<String> {
            val clean = source.trim()
            val normalized = when {
                clean.startsWith("/data/data/") ->
                    "/data/user/0/" + clean.removePrefix("/data/data/")
                clean.startsWith("/data/user/0/") || clean.startsWith("/data/user_de/0/") -> clean
                else -> null
            }
            val candidates = mutableListOf(clean)
            if (normalized != null && !clean.startsWith("/proc/1/root/")) {
                candidates += "/proc/1/root$normalized"
            }
            return candidates.distinct()
        }

        fun isDatabaseSource(source: String): Boolean {
            val lower = source.lowercase()
            return lower.endsWith(".db") || lower.endsWith(".sqlite") ||
                lower.endsWith(".sqlite3") || lower.endsWith("/external.db") ||
                lower.endsWith("/internal.db")
        }

        /**
         * Copy command with namespace fallback and optional SQLite
         * WAL/SHM sidecars. Sidecars are copied when present and reported
         * absent when a checkpoint already folded them into the main file;
         * absence never fails the copy. Markers ride stdout for reporting.
         */
        fun copyCommand(source: String, destPath: String, appUid: Int, removeDest: Boolean): String {
            val candidates = candidateSources(source)
            return buildString {
                append("set -u; ")
                if (removeDest) append("rm -rf -- ").append(shellQuote(destPath)).append(" || exit 1; ")
                append("src=''; ")
                for (candidate in candidates) {
                    append("if [ -z \"\$src\" ] && cp -a -- ").append(shellQuote(candidate)).append(' ')
                        .append(shellQuote(destPath)).append(" 2>/dev/null; then src=")
                        .append(shellQuote(candidate)).append("; else rm -rf -- ").append(shellQuote(destPath)).append(" 2>/dev/null; fi; ")
                }
                append("[ -n \"\$src\" ] || { echo ").append(shellQuote("protected copy failed; tried " + candidates.joinToString(", ")))
                    .append(" >&2; exit 1; }; ")
                append("echo \"AH2_RESOLVED_SOURCE=\$src\"; ")
                if (isDatabaseSource(source)) {
                    for (suffix in listOf("-wal", "-shm")) {
                        append("if [ -f \"\$src$suffix\" ]; then cp -a -- \"\$src$suffix\" ")
                            .append(shellQuote(destPath + suffix))
                            .append(" && echo 'AH2_SIDECAR$suffix=present' || echo 'AH2_SIDECAR$suffix=copy-failed'; ")
                            .append("else echo 'AH2_SIDECAR$suffix=absent'; fi; ")
                    }
                }
                append("chown -R ").append(appUid).append(':').append(appUid).append(' ')
                    .append(shellQuote(destPath)).append(' ')
                    .append(shellQuote(destPath + "-wal")).append(' ')
                    .append(shellQuote(destPath + "-shm")).append(" 2>/dev/null; ")
                append("chmod -R u+rwX ").append(shellQuote(destPath)).append(' ')
                    .append(shellQuote(destPath + "-wal")).append(' ')
                    .append(shellQuote(destPath + "-shm")).append(" 2>/dev/null; true")
            }
        }

        fun resolvedSource(source: String, output: String): String =
            output.lineSequence().firstOrNull { it.startsWith("AH2_RESOLVED_SOURCE=") }
                ?.removePrefix("AH2_RESOLVED_SOURCE=")?.trim()?.takeIf { it.isNotEmpty() } ?: source

        fun sidecarReport(source: String, output: String): String {
            if (!isDatabaseSource(source)) return ""
            fun state(suffix: String): String =
                output.lineSequence().firstOrNull { it.startsWith("AH2_SIDECAR$suffix=") }
                    ?.substringAfter('=')?.trim() ?: "unknown"
            val wal = state("-wal")
            val shm = state("-shm")
            return " SQLite sidecars: -wal $wal, -shm $shm " +
                "(absent is expected after a checkpoint and does not fail the copy). " +
                "Warning: .db copied without checkpointing the source, so main file and " +
                "sidecars are not an atomic snapshot; run integrity_check on the copy, " +
                "or quiesce/checkpoint the source and recopy before trusting row counts."
        }
    }
}
