package com.androidharness.app.tools.mcp

import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolFailure
import com.androidharness.app.tools.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Bridges one MCP server tool into the harness Tool surface. The exposed name
 * is the sanitized `mcp__<server>__<tool>`; the ORIGINAL name is what goes on
 * the wire. Always non-read-only, so every call goes through the harness's
 * normal permission gating.
 */
class McpToolAdapter(
    private val serverName: String,
    private val info: McpToolInfo,
    private val connection: McpConnection,
    /** Execution host beyond the config (e.g. SSH-forwarded stdio); empty = on-device. */
    private val executionBinding: String = "",
    private val onDead: () -> Unit = {},
) : Tool {

    override val name: String = McpNames.toolName(serverName, info.name)
    override val description: String =
        "[MCP server: $serverName] " + info.description.ifBlank {
            "Tool provided by the '$serverName' MCP server."
        }
    override val parametersSchema: JsonObject = normalizeMcpSchema(info.inputSchema)
    override val isReadOnly: Boolean = false

    init {
        // Same chars/4 estimate as ContextBreakdown.groupTools, aggregated per
        // server so a bloated plugin/MCP tool set is visible in logcat under
        // one searchable tag instead of only in the context panel.
        McpToolSchemaAccounting.record(
            serverName, name, description.length + parametersSchema.toString().length,
        )
    }

    /**
     * Exact arguments bound to the endpoint/config this connection actually
     * reaches (plus SSH execution host when forwarded): one approved MCP
     * call never pre-approves another call, and reconfiguring a same-named
     * server to a different endpoint inherits no saved approvals.
     */
    override fun grantKeyFor(args: JsonObject): String =
        com.androidharness.app.tools.ExactArgumentGrants.grantKey(
            name, args, connection.config.grantBinding() + "|" + executionBinding,
        )

    override fun isAvailable(ctx: ToolContext): Boolean = connection.isAlive

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        if (!connection.isAlive) {
            onDead()
            return ToolResult(
                false,
                "MCP server '$serverName' is not connected (it exited or crashed). " +
                    "It will be restarted before the next run; retry then, or tell the user " +
                    "to check the server configuration in Settings → MCP servers.",
            )
        }
        return try {
            val (text, isError) = connection.callTool(info.name, args)
            ToolResult(!isError, text)
        } catch (e: ToolFailure) {
            if (!connection.isAlive) onDead()
            ToolResult(false, e.message ?: "MCP tool '${info.name}' failed")
        } catch (e: Exception) {
            if (!connection.isAlive) onDead()
            ToolResult(false, "MCP tool '${info.name}' failed: ${e.message}")
        }
    }
}

/**
 * Guarantees the schema providers require: an object type at the root.
 * Keys are canonicalized into sorted order at every level: a server that
 * returns the same schema with keys in a different order after a restart
 * must not change the request bytes and break the prompt-cache prefix.
 * Array order is preserved, it can be meaningful (enum, required).
 * Canonicalization is lossless: explicit JsonNull values and empty
 * required/examples arrays are preserved exactly as the server sent them.
 * Dropping them would change the schema the model sees and could turn a
 * deliberate null default or const into an absent one.
 */
internal fun normalizeMcpSchema(raw: JsonObject): JsonObject = canonicalJsonKeys(when {
    raw.isEmpty() -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }
    raw.containsKey("type") -> raw
    else -> buildJsonObject {
        put("type", "object")
        raw.forEach { (k, v) -> put(k, v) }
    }
}) as JsonObject

/**
 * Per-server MCP tool payload accounting. Adapters are recreated every run,
 * so totals are keyed by tool name and only logged when a server's aggregate
 * actually changes, which keeps this to about one line per server per change.
 */
internal object McpToolSchemaAccounting {
    private const val TAG = "AH2ToolSchema"
    private val charsByServer = mutableMapOf<String, MutableMap<String, Int>>()
    private val loggedTotals = mutableMapOf<String, Int>()

    @Synchronized
    fun record(server: String, tool: String, chars: Int) {
        val tools = charsByServer.getOrPut(server) { mutableMapOf() }
        tools[tool] = chars
        val total = tools.values.sum()
        if (loggedTotals[server] == total) return
        loggedTotals[server] = total
        // runCatching: android.util.Log is a stub in JVM unit tests.
        runCatching {
            android.util.Log.i(TAG, "server=$server tools=${tools.size} schemaChars=$total estTokens=${total / 4}")
        }
    }
}

private fun canonicalJsonKeys(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> buildJsonObject {
        element.entries
            .sortedBy { it.key }
            .forEach { (key, value) -> put(key, canonicalJsonKeys(value)) }
    }
    is JsonArray -> JsonArray(element.map(::canonicalJsonKeys))
    else -> element
}
