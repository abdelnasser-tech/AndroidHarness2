package com.androidharness.app.agent

import com.androidharness.app.tools.ExactArgumentGrants
import com.androidharness.app.tools.ShellPolicy

/**
 * Display-only label for a remembered-permission grant key.
 *
 * Exact-argument keys are deliberately content-free (a SHA-256 binds the
 * arguments without storing them), so the honest label is the tool plus a
 * short fingerprint that only tells rows apart — never the arguments, and
 * never the full digest. Shell keys already store backend, cwd, and the
 * exact command, so those are shown decoded. Anything unrecognized falls
 * through to its raw suffix: this screen is the revocation surface and must
 * never pretty-print a key it does not understand into looking safer.
 *
 * Parsing only; the key itself is never mutated and remains the identity
 * used for matching and revoke.
 */
internal data class GrantLabel(
    val title: String,
    /** Shell backend ("auto"/"shizuku"/"root") when the title needs it. */
    val backend: String? = null,
    val detail: Detail? = null,
    /** Verbatim command for shell grants (legacy keys: the raw suffix). */
    val monospace: String? = null,
) {
    sealed interface Detail {
        /** One exact call; [fingerprint] is the first 8 hex of the digest. */
        data class ExactCall(val fingerprint: String) : Detail
        /** One exact call, this run only, never saved. */
        data object OnceOnly : Detail
        /** Shell working directory, decoded; "." is the workspace root. */
        data class Cwd(val path: String) : Detail
        /** Pre-backend/cwd shell key; no longer matches new approvals. */
        data object Legacy : Detail
        /** Unknown/malformed suffix, shown verbatim. */
        data class Raw(val text: String) : Detail
    }
}

internal fun grantLabel(key: String): GrantLabel {
    // Workspace routing id is not part of the permission's meaning.
    val base = key.replace(Regex("^workspace:[^:]+:"), "")
    if (base.isEmpty()) return GrantLabel(title = key)
    val hash = base.indexOf('#')
    if (hash < 0) return GrantLabel(title = humanizeTool(base))
    val tool = base.substring(0, hash)
    val suffix = base.substring(hash + 1)
    if (tool.isEmpty() || suffix.isEmpty()) {
        return GrantLabel(title = humanizeTool(tool.ifEmpty { base }),
            detail = GrantLabel.Detail.Raw(suffix))
    }
    return when {
        suffix.startsWith("args:") ->
            if (ExactArgumentGrants.isExactKey(tool, base)) {
                GrantLabel(humanizeTool(tool),
                    detail = GrantLabel.Detail.ExactCall(
                        suffix.removePrefix("args:").take(8)))
            } else {
                GrantLabel(humanizeTool(tool), detail = GrantLabel.Detail.Raw(suffix))
            }
        suffix.startsWith("once:") -> {
            val digest = suffix.removePrefix("once:")
            if (digest.isNotEmpty() && digest.length <= 64 &&
                digest.all { it in '0'..'9' || it in 'a'..'f' }
            ) {
                GrantLabel(humanizeTool(tool), detail = GrantLabel.Detail.OnceOnly)
            } else {
                GrantLabel(humanizeTool(tool), detail = GrantLabel.Detail.Raw(suffix))
            }
        }
        ShellPolicy.isShellTool(tool) -> {
            val parts = ShellPolicy.grantPartsOfKey(suffix)
            if (parts == null) {
                GrantLabel(humanizeTool(tool),
                    detail = GrantLabel.Detail.Legacy, monospace = suffix)
            } else {
                GrantLabel(humanizeTool(tool), backend = parts.backend,
                    detail = GrantLabel.Detail.Cwd(parts.cwd),
                    monospace = parts.command)
            }
        }
        else -> GrantLabel(humanizeTool(tool), detail = GrantLabel.Detail.Raw(suffix))
    }
}

/** `write_file` -> "Write file"; `mcp__github__create_issue` -> "Github · Create issue". */
private fun humanizeTool(tool: String): String {
    if (tool.startsWith("mcp__")) {
        val segments = tool.removePrefix("mcp__").split("__").filter { it.isNotEmpty() }
        if (segments.size >= 2) {
            return segments.joinToString(" · ") { humanizeSegment(it) }
        }
    }
    return humanizeSegment(tool)
}

private fun humanizeSegment(segment: String): String {
    val words = segment.split('_', '-').filter { it.isNotEmpty() }
    if (words.isEmpty()) return segment
    return words.joinToString(" ").replaceFirstChar { it.uppercaseChar() }
}
