package com.androidharness.app.tools

import com.androidharness.app.workspace.FsNode

/**
 * Fresh tool-result cap with lossless spill.
 *
 * A single grep/read/shell dump used to enter model context at up to
 * 50-100k chars and stay there until stale hygiene eventually shrank
 * it; one decompile turn appended 793k chars of tool results. Results
 * over [THRESHOLD_CHARS] now keep a head and tail in context and spill
 * the full text to a workspace file named in the notice, with exact
 * retrieval instructions. Nothing is truncated silently: if the spill
 * write fails the full output is kept. Exempt tools carry schemas or
 * already-paged text the model must see verbatim.
 */
internal object ToolOutputSpill {
    const val THRESHOLD_CHARS = 20_000
    const val HEAD_CHARS = 12_000
    const val TAIL_CHARS = 6_000

    private val EXEMPT = setOf(
        "tool_search", "read_tool_output", "todo_write",
    )

    fun isExempt(toolName: String): Boolean = toolName in EXEMPT

    /**
     * Workspace-relative spill path for a tool call, filesystem-safe.
     *
     * The content hash is load-bearing: call ids are recycled across
     * chats and providers (call_0, call_1, …) and sanitizing folds
     * distinct ids together, so an id-only path let a later spill in
     * the same workspace overwrite an earlier one — the notice
     * frozen in history then retrieved a different call's output.
     * Same id + same bytes keeps the same path, so a rewrite is
     * idempotent; different bytes never collide.
     */
    fun spillPath(callId: String, output: String): String {
        val safe = callId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").take(48).ifBlank { "output" }
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(output.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        return ".harness/tool-output/$safe-$hash.txt"
    }

    /**
     * Write [full] to [path] so the final path only ever holds the
     * complete text or nothing new: write a temp sibling, verify it,
     * then rename over the final name. A plain writeText was atomic
     * on the file and SSH filesystems but truncates in place on SAF,
     * so process death mid-rewrite of an identical spill destroyed
     * the previously complete file an earlier history notice points
     * at, and a provider short-write could leave a partial file
     * under a notice claiming the full output. An already-complete
     * file at [path] is left untouched. Returns [path] on verified
     * success, null on any failure (caller keeps the full output).
     */
    fun writeAtomically(resolve: (String) -> FsNode, path: String, full: String): String? {
        val expectedBytes = full.toByteArray(Charsets.UTF_8).size.toLong()
        fun verified(node: FsNode): Boolean {
            if (!node.exists || !node.isFile) return false
            // A wildly wrong length cannot be [full]; don't read it.
            // A plausible length still needs the content check:
            // same-size corrupt bytes would pass a length test, and
            // some providers report a stale length for good bytes.
            if (node.length > expectedBytes * 2 + 1024) return false
            return runCatching { node.readText() == full }.getOrDefault(false)
        }
        var tempPath: String? = null
        return try {
            if (verified(resolve(path))) return path
            val temp = "$path.tmp-" + java.util.UUID.randomUUID()
            tempPath = temp
            val tempNode = resolve(temp)
            tempNode.writeText(full)
            if (!verified(resolve(temp))) {
                runCatching { resolve(temp).delete() }
                return null
            }
            val finalName = path.substringAfterLast('/')
            val renamed = runCatching { resolve(temp).renameTo(finalName) }
                .getOrDefault(false) || run {
                // SAF/SSH rename refuses an existing destination.
                // The existing file is not verified-complete (checked
                // above), so replacing it loses nothing sound.
                val existing = resolve(path)
                if (existing.exists) existing.delete()
                runCatching { resolve(temp).renameTo(finalName) }.getOrDefault(false)
            }
            if (!renamed || !verified(resolve(path))) {
                runCatching { resolve(temp).delete() }
                // Never leave a partial file under the notice path.
                runCatching { resolve(path).takeIf { !verified(it) }?.delete() }
                return null
            }
            path
        } catch (_: Exception) {
            tempPath?.let { runCatching { resolve(it).delete() } }
            null
        }
    }

    /**
     * Cap [output] for context. [spill] writes the full text and
     * returns its workspace-relative path, or null when the write is
     * not possible; on null the full output is returned unchanged.
     */
    fun cap(toolName: String, output: String, spill: (String) -> String?): String {
        if (isExempt(toolName) || output.length <= THRESHOLD_CHARS) return output
        // Image envelopes are structured JSON the harness parses back.
        if ("\"image_attached\"" in output) return output
        val path = runCatching { spill(output) }.getOrNull() ?: return output
        // Cut on code-point boundaries: a lone surrogate at either
        // cut serializes differently per provider/wire, so the
        // committed bytes would not replay identically. Omitted
        // count is recomputed from the actual cuts, not the nominal
        // head/tail sizes.
        val headEnd = com.androidharness.app.core.ToolOutputText
            .safeHeadEnd(output, HEAD_CHARS)
        val tailStart = com.androidharness.app.core.ToolOutputText
            .safeTailStart(output, output.length - TAIL_CHARS)
        val omitted = tailStart - headEnd
        return buildString {
            append(output, 0, headEnd)
            append("\n[tool output capped for context: $omitted of ${output.length} chars omitted here. ")
            append("Full output saved to $path. Retrieve the omitted middle with ")
            append("read_file path=\"$path\" offset/limit (line paging), or shell grep/sed on that path. ")
            append("Do not rerun the tool just to see the middle.]\n")
            append(output, tailStart, output.length)
        }
    }
}

/**
 * Guarded pipefail prelude for user shell commands.
 *
 * Without it `build 2>&1 | tail -50` reports tail's exit (0) for a
 * failed build on every route. The subshell probe makes the prelude a
 * no-op where the shell lacks pipefail (a plain `set -o pipefail`
 * special-builtin error can kill a non-interactive dash, a real risk
 * on the SSH route), sets it in bash/mksh where supported, and the
 * command can still opt out with `set +o pipefail`. Applied at the
 * tool layer only, so internal router callers keep their semantics.
 * Intentional handling (`cmd || true`, `cmd | grep x || echo none`)
 * is untouched: pipefail only changes a pipeline's own status.
 */
internal object ShellPipefail {
    const val PRELUDE = "(set -o pipefail) 2>/dev/null && set -o pipefail; "

    fun wrap(command: String): String =
        if (command.startsWith(PRELUDE)) command else PRELUDE + command
}
