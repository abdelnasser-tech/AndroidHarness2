package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Identical read-only calls in one turn run once. Repeats return a short
 * pointer to the first result, which is already in context, instead of
 * re-running and re-billing the same output. A third identical call is
 * loop-guarded with a stop and batching hint. Any mutating call clears
 * the cache, because state may have changed and a re-read is legitimate.
 */
internal object ReadOnlyToolCallPolicy {
    /**
     * Deterministic reads only. Identical text is not identical effect:
     * time-varying, network, browser, device-state and image tools are
     * never cached, even when the tool declares itself read-only.
     */
    private val deterministicTools = setOf(
        "skill_view", "skills_list", "read_file", "list_dir", "search_files",
        "grep", "file_info", "file_history", "git_diff", "git_log", "git_show",
        "git_status", "git_branch", "codegraph_explore", "codegraph_node",
        "codegraph_impact", "codegraph_affected", "reference_read",
        "memory_read", "memory_search", "recall", "search_agent_knowledge",
        "read_artifact", "read_tool_output", "tool_search", "visual_guide",
        "read_chat_text", "read_chat_snippet", "search_chats",
    )

    /** App-state scripts describe a moment; repeats only dedupe briefly. */
    const val APP_STATE_VALIDITY_MS = 10_000L

    fun signature(call: ToolCallData): String {
        val normalized = runCatching {
            canonical(Json.parseToJsonElement(call.argumentsJson), toolName = call.name)
        }.getOrDefault(call.argumentsJson.trim())
        return "${call.name}:$normalized"
    }

    /**
     * Shell loop key: whitespace and a trailing separator do not make a
     * retry a different command, and timeout budget does not change the
     * failure identity. Access route stays in the key because root versus
     * app shell is a real state change.
     */
    internal fun normalizeShellCommand(command: String): String {
        // Strip comments and collapse whitespace outside quotes only:
        // quoted text is data, and a # inside a token or ${#...} is not
        // a comment. A comment starts at a token boundary outside quotes
        // and runs to end of line.
        val out = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var pendingSpace = false
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (quote != null) {
                if (pendingSpace) { out.append(' '); pendingSpace = false }
                out.append(c)
                if (escaped) escaped = false
                else if (c == '\\' && quote == '"') escaped = true
                else if (c == quote) quote = null
                i++
                continue
            }
            when {
                c == '#' && (pendingSpace || out.isEmpty() || out.last() in " \t\n;&|(") -> {
                    while (i < command.length && command[i] != '\n') i++
                }
                c.isWhitespace() -> { pendingSpace = out.isNotEmpty(); i++ }
                else -> {
                    if (pendingSpace) { out.append(' '); pendingSpace = false }
                    if (c == '\'' || c == '"') quote = c
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString().trim().trimEnd(';', ' ')
    }

    // Trivially-different retries must not evade dedupe/loop-breaker:
    // 1 vs 1.0 vs 1e0, and path spellings ./x vs x vs x//y, are the same call.
    private val pathKeys = setOf("path", "file_path", "dir", "directory", "cwd", "filePath")

    private fun canonical(element: JsonElement, key: String? = null, toolName: String? = null): String = when (element) {
        is JsonObject -> element.entries
            .filterNot { toolName in setOf("shell", "shell_background", "device_owner_shell") &&
                it.key in setOf("timeout", "timeout_seconds", "timeoutSeconds", "timeout_ms") }
            .sortedBy { it.key }
            .joinToString(",", "{", "}") { "${JsonPrimitive(it.key)}:${canonical(it.value, it.key, toolName)}" }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it, key, toolName) }
        is JsonPrimitive -> when {
            element.isString -> JsonPrimitive(when {
                key in pathKeys -> normalizePath(element.content)
                key == "command" && toolName in setOf("shell", "shell_background", "device_owner_shell") ->
                    normalizeShellCommand(element.content)
                else -> element.content
            }).toString()
            else -> runCatching {
                java.math.BigDecimal(element.content).stripTrailingZeros().toPlainString()
            }.getOrDefault(element.content)
        }
        else -> element.toString()
    }

    private fun normalizePath(raw: String): String {
        var path = raw.trim().replace(Regex("/+"), "/")
        while (path.startsWith("./")) path = path.removePrefix("./")
        if (path.length > 1) path = path.trimEnd('/')
        return path
    }

    fun eligible(call: ToolCallData, toolReadOnly: Boolean?): Boolean {
        if (toolReadOnly == true && call.name in deterministicTools) return true
        if (call.name != "shell") return false
        val command = runCatching {
            Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return false
        return shellReadOnly(command)
    }

    /** How long a cached result stays valid; app-state is a snapshot. */
    fun validityMs(call: ToolCallData): Long {
        if (call.name != "shell") return Long.MAX_VALUE
        val command = runCatching {
            Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
        }.getOrNull().orEmpty().lowercase()
        return if ("app-state" in command || "app_state" in command) APP_STATE_VALIDITY_MS
            else Long.MAX_VALUE
    }

    /**
     * Conservative shell classifier. Only plain read commands, pipelines
     * and && chains of them, and status-style scripts qualify. Anything
     * with redirection, substitution, backgrounding or an unknown verb
     * is treated as mutating.
     */
    fun shellReadOnly(command: String): Boolean {
        val text = command.trim()
        if (text.isEmpty() || text.any { it == '\n' || it == '>' || it == '<' || it == '`' }) return false
        if ("$(" in text || "\${" in text || "||" in text || ";" in text) return false
        if (Regex("""\b(date|time|now|today)\b""").containsMatchIn(text.lowercase())) return false
        if (Regex("""(?<!&)&(?!&)""").containsMatchIn(text)) return false
        // Chained/piped writes are never read-only recovery, even when
        // the first stage reads: cat x | tee f, ls && cp a b.
        if (Regex("""(?i)(^|[|&]\s*)(tee|cp|mv|rm|dd|install|ln|mkdir|touch|chmod|chown|truncate|shred)\b""")
                .containsMatchIn(text)) return false
        val segments = text.split(Regex("""\s*(?:&&|\|)\s*""")).filter { it.isNotBlank() }
        return segments.isNotEmpty() && segments.all(::segmentReadOnly)
    }

    private fun segmentReadOnly(segment: String): Boolean {
        val tokens = tokenize(segment) ?: return false
        if (tokens.isEmpty()) return false
        var index = 0
        while (index < tokens.size && Regex("""^[A-Za-z_][A-Za-z0-9_]*=""").containsMatchIn(tokens[index])) {
            // Loader/interpreter env can turn a read verb into arbitrary
            // code execution; never recovery-allowlist it.
            val name = tokens[index].substringBefore('=')
            if (name in setOf("LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "PYTHONPATH",
                    "PYTHONSTARTUP", "NODE_OPTIONS", "BASH_ENV", "ENV", "ZDOTDIR")) return false
            index++
        }
        if (index >= tokens.size) return false
        // A relative-path verb is a workspace script wearing a read
        // verb's name (./cat, bin/grep); only bare verbs and system or
        // prefix absolute paths qualify.
        val rawVerb = tokens[index]
        if ('/' in rawVerb && !rawVerb.startsWith("/system/bin/") &&
            !rawVerb.startsWith("/bin/") && !rawVerb.startsWith("/usr/bin/") &&
            !rawVerb.contains("/files/usr/bin/") && !rawVerb.contains("/prefix/bin/")) return false
        val verb = rawVerb.substringAfterLast('/')
        val rest = tokens.drop(index + 1)
        return when (verb) {
            "cat", "head", "tail", "wc", "ls", "stat", "file", "pwd",
            "sha256sum", "md5sum", "readlink", "realpath", "basename", "dirname" ->
                rest.none { it in setOf("-i", "--in-place") }
            "grep", "rg", "egrep", "fgrep" -> rest.none {
                it.startsWith("--pre") || it.startsWith("--hostname-bin") ||
                    it == "--write" || mutatingFlag(it)
            }
            // sed -n still writes via w/e commands and s///w; reject any
            // script token carrying them, plus in-place editing.
            "sed" -> rest.any { it == "-n" || it.startsWith("-n") } &&
                rest.none { it.startsWith("-i") || it == "--in-place" } &&
                rest.none { token ->
                    Regex("""(^|[;{])\s*[we]\s+\S""").containsMatchIn(token) ||
                        Regex("""s(.).*\1.*\1[0-9gp]*w""").containsMatchIn(token)
                }
            "git" -> rest.firstOrNull() in setOf(
                "status", "diff", "log", "show", "rev-parse", "branch", "ls-files", "describe",
            ) && rest.none {
                it in setOf("-D", "-d", "--delete", "--force") ||
                    it.startsWith("--output") || it.startsWith("--ext-diff") ||
                    it.startsWith("--textconv") || mutatingFlag(it)
            }
            // Scripts are never assumed side-effect free. The one named
            // exception is an app-state snapshot, cached for seconds only.
            "sh", "bash" -> scriptReadOnly(rest, ".sh")
            "python", "python3" -> scriptReadOnly(rest, ".py")
            else -> (verb == "app-state.sh" || verb == "app_state.sh") &&
                rest.none(::mutatingFlag)
        }
    }

    private fun scriptReadOnly(rest: List<String>, extension: String): Boolean {
        if (rest.any { it in setOf("-c", "-m", "-e", "--eval") }) return false
        val script = rest.firstOrNull { !it.startsWith("-") } ?: return false
        if (!script.endsWith(extension)) return false
        val base = script.substringAfterLast('/').lowercase()
        return base in setOf("app-state$extension", "app_state$extension") &&
            rest.none(::mutatingFlag)
    }

    /** Shared with LoopGuard's mirrored shell classifier; one flag list. */
    internal fun mutatingFlag(token: String): Boolean {
        val lower = token.lowercase()
        return lower in setOf(
            "--write", "--apply", "--fix", "--delete", "--remove", "--install",
            "--update", "--set", "--save", "--force", "-f",
        ) || lower.startsWith("--output=") || lower.startsWith("--out=")
    }

    private fun tokenize(segment: String): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < segment.length) {
            while (i < segment.length && segment[i].isWhitespace()) i++
            if (i >= segment.length) break
            val sb = StringBuilder()
            var quote: Char? = null
            while (i < segment.length) {
                val c = segment[i]
                if (quote != null) {
                    if (c == quote) quote = null else sb.append(c)
                    i++
                } else if (c == '\'' || c == '"') {
                    quote = c; i++
                } else if (c.isWhitespace()) break
                else { sb.append(c); i++ }
            }
            if (quote != null) return null
            out += sb.toString()
        }
        return out
    }
}

internal class TurnToolCallCache {
    sealed interface Decision {
        data class Execute(val claim: CompletableDeferred<ToolResult>) : Decision
        data class Wait(val claim: CompletableDeferred<ToolResult>, val count: Int) : Decision
        data class Cached(val result: ToolResult, val count: Int) : Decision
    }

    private val lock = Any()
    private val counts = mutableMapOf<String, Int>()
    private val done = mutableMapOf<String, Pair<ToolResult, Long>>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<ToolResult>>()

    fun begin(
        signature: String,
        validityMs: Long = Long.MAX_VALUE,
        nowMs: Long = System.currentTimeMillis(),
    ): Decision = synchronized(lock) {
        done[signature]?.let { (result, atMs) ->
            if (nowMs - atMs <= validityMs) {
                val count = (counts[signature] ?: 0) + 1
                counts[signature] = count
                return@synchronized Decision.Cached(result, count)
            }
            // Snapshot expired: a fresh read is legitimate, loop count resets.
            done.remove(signature); counts.remove(signature)
        }
        val count = (counts[signature] ?: 0) + 1
        counts[signature] = count
        inFlight[signature]?.let { return@synchronized Decision.Wait(it, count) }
        val claim = CompletableDeferred<ToolResult>()
        inFlight[signature] = claim
        Decision.Execute(claim)
    }

    fun finish(signature: String, claim: CompletableDeferred<ToolResult>, result: ToolResult) {
        synchronized(lock) {
            if (inFlight[signature] === claim) inFlight.remove(signature)
            if (result.ok) done[signature] = result to System.currentTimeMillis() else counts.remove(signature)
        }
        if (!claim.isCompleted) claim.complete(result)
    }

    fun abandon(signature: String, claim: CompletableDeferred<ToolResult>, error: Throwable) {
        synchronized(lock) {
            if (inFlight[signature] === claim) inFlight.remove(signature)
            counts.remove(signature)
        }
        if (!claim.isCompleted) claim.completeExceptionally(error)
    }

    /** A mutating call ran: earlier reads may be stale, so re-reads are legitimate again. */
    fun invalidate() = synchronized(lock) {
        counts.clear(); done.clear()
    }

    companion object {
        // No count in the >=3 text: this note lands in history, so a
        // rising count made every repeated refusal different bytes
        // that stay in the prefix (and compaction) forever. Frozen
        // wording keeps repeat refusals byte-identical.
        fun repeatNote(toolName: String, count: Int): String = if (count >= 3)
            "Loop guard: this exact $toolName call has now been requested repeatedly in this turn. " +
                "It was not re-run. The first result above is unchanged because no mutating call ran in between. " +
                "Stop repeating it. Use that result, batch different reads into one round, or change the inputs."
        else
            "Deduped: this exact $toolName call already ran in this turn and no mutating call ran in between, " +
                "so it was not re-run. Use the first result above; it is unchanged."
    }
}
