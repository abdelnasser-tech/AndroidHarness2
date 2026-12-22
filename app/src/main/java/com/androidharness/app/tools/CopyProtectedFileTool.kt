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
            // cp -a preserves bytes and links; ownership/mode are then handed
            // back to the app UID so workspace tools can read the copy.
            // chown/chmod are best-effort on shared storage, readability is
            // verified below from the app UID either way.
            val command = buildString {
                if (overwrite && dest.exists()) append("rm -rf -- ").append(shellQuote(dest.path)).append(" && ")
                append("cp -a -- ").append(shellQuote(source)).append(' ').append(shellQuote(dest.path))
                append(" && chown -R ").append(appUid).append(':').append(appUid).append(' ').append(shellQuote(dest.path)).append(" 2>/dev/null")
                append("; chmod -R u+rwX ").append(shellQuote(dest.path)).append(" 2>/dev/null; true")
            }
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
            val bytes = if (dest.isDirectory) dest.walkTopDown().filter { it.isFile }.sumOf { it.length() } else dest.length()
            ToolResult(true, "Copied $source -> $destination ($bytes bytes, binary-safe). Parse the workspace copy; the original was not modified.")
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
    }
}
