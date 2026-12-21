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
    private val neverCache = setOf(
        "ask_user", "browser_wait_for", "subagent_wait", "subagent_status",
        "read_screen", "read_logcat", "task", "todo_write",
    )

    fun signature(call: ToolCallData): String {
        val normalized = runCatching {
            canonical(Json.parseToJsonElement(call.argumentsJson))
        }.getOrDefault(call.argumentsJson.trim())
        return "${call.name}:$normalized"
    }

    private fun canonical(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { "${JsonPrimitive(it.key)}:${canonical(it.value)}" }
        is JsonArray -> element.joinToString(",", "[", "]") { canonical(it) }
        else -> element.toString()
    }

    fun eligible(call: ToolCallData, toolReadOnly: Boolean?): Boolean {
        if (call.name in neverCache) return false
        if (toolReadOnly == true) return true
        if (call.name != "shell") return false
        val command = runCatching {
            Json.parseToJsonElement(call.argumentsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return false
        return shellReadOnly(command)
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
        if (Regex("""(?<!&)&(?!&)""").containsMatchIn(text)) return false
        val segments = text.split(Regex("""\s*(?:&&|\|)\s*""")).filter { it.isNotBlank() }
        return segments.isNotEmpty() && segments.all(::segmentReadOnly)
    }

    private fun segmentReadOnly(segment: String): Boolean {
        val tokens = tokenize(segment) ?: return false
        if (tokens.isEmpty()) return false
        var index = 0
        while (index < tokens.size && Regex("""^[A-Za-z_][A-Za-z0-9_]*=""").containsMatchIn(tokens[index])) index++
        if (index >= tokens.size) return false
        val verb = tokens[index].substringAfterLast('/')
        val rest = tokens.drop(index + 1)
        return when (verb) {
            "cat", "head", "tail", "wc", "ls", "stat", "file", "pwd", "date", "whoami", "id",
            "uname", "df", "du", "ps", "getprop", "sha256sum", "md5sum", "readlink", "realpath",
            "basename", "dirname", "echo", "printf", "true", "test", "[", "which", "type",
            "dumpsys", "logcat" -> rest.none { it in setOf("-i", "--in-place") }
            "grep", "rg", "egrep", "fgrep" -> rest.none { it.startsWith("--pre") || it == "-f" && false }
            "find" -> rest.none {
                it in setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprintf", "-fls")
            }
            "sed" -> rest.any { it == "-n" || it.startsWith("-n") } && rest.none { it.startsWith("-i") }
            "git" -> rest.firstOrNull() in setOf(
                "status", "diff", "log", "show", "rev-parse", "branch", "ls-files", "describe",
            ) && rest.none { it in setOf("-D", "-d", "--delete", "--force") }
            "pm" -> rest.firstOrNull() in setOf("list", "path", "dump")
            "settings" -> rest.firstOrNull() == "get"
            "cmd" -> rest.take(2) == listOf("package", "list") || rest.firstOrNull() == "activity" &&
                rest.getOrNull(1) in setOf("get-config", "stack")
            "sh", "bash" -> scriptReadOnly(rest, ".sh")
            "python", "python3" -> scriptReadOnly(rest, ".py")
            "node" -> scriptReadOnly(rest, ".js")
            else -> verb.endsWith(".sh") && scriptNameReadOnly(verb) &&
                rest.none(::mutatingFlag)
        }
    }

    private fun scriptReadOnly(rest: List<String>, extension: String): Boolean {
        if (rest.any { it in setOf("-c", "-m", "-e", "--eval") }) return false
        val script = rest.firstOrNull { !it.startsWith("-") } ?: return false
        if (!script.endsWith(extension)) return false
        return scriptNameReadOnly(script.substringAfterLast('/')) && rest.none(::mutatingFlag)
    }

    private fun scriptNameReadOnly(name: String): Boolean {
        val lower = name.lowercase()
        return listOf(
            "app-state", "app_state", "status", "state", "read", "check", "inspect",
            "list", "show", "report", "diagnose", "doctor", "probe", "snapshot", "info",
        ).any { it in lower }
    }

    private fun mutatingFlag(token: String): Boolean {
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
    private val done = mutableMapOf<String, ToolResult>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<ToolResult>>()

    fun begin(signature: String): Decision = synchronized(lock) {
        val count = (counts[signature] ?: 0) + 1
        counts[signature] = count
        done[signature]?.let { return@synchronized Decision.Cached(it, count) }
        inFlight[signature]?.let { return@synchronized Decision.Wait(it, count) }
        val claim = CompletableDeferred<ToolResult>()
        inFlight[signature] = claim
        Decision.Execute(claim)
    }

    fun finish(signature: String, claim: CompletableDeferred<ToolResult>, result: ToolResult) {
        synchronized(lock) {
            if (inFlight[signature] === claim) inFlight.remove(signature)
            if (result.ok) done[signature] = result else counts.remove(signature)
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
        fun repeatNote(toolName: String, count: Int): String = if (count >= 3)
            "Loop guard: this exact $toolName call has now been requested $count times in this turn. " +
                "It was not re-run. The first result above is unchanged because no mutating call ran in between. " +
                "Stop repeating it. Use that result, batch different reads into one round, or change the inputs."
        else
            "Deduped: this exact $toolName call already ran in this turn and no mutating call ran in between, " +
                "so it was not re-run. Use the first result above; it is unchanged."
    }
}
