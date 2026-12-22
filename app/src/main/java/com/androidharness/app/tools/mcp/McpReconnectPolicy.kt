package com.androidharness.app.tools.mcp

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Persisted marker that a server connected successfully at least once
 * (via a run, a Test, or an OAuth completion). Only app-side servers from
 * mcp-servers.json are ever recorded; workspace `.harness/mcp.json` servers
 * stay lazy on purpose so a cloned repo's config never spawns commands at
 * app start (security-battery D1).
 */
@Serializable
data class McpStoredStatus(
    val toolCount: Int = 0,
    val connectedAtMs: Long = 0,
    /** Terminal failure reason; the server is not retried until manually retried or its config changes. */
    val unsupportedReason: String = "",
    val unsupportedAtMs: Long = 0,
)

/**
 * Pure decision logic for startup auto-reconnect and foreground warming:
 * every enabled app-side server warms, whether or not it has connected
 * before, so its tools are ready before the first run instead of appearing
 * on the next one and changing the tool snapshot between runs. A past
 * failure never disqualifies a server, networks come up after the app
 * does, and a fresh attempt each launch is the whole point. Only a
 * terminal unsupported verdict keeps a server down.
 */
object McpReconnectPolicy {

    private val json = Json { ignoreUnknownKeys = true }
    private val mapSerializer = MapSerializer(String.serializer(), McpStoredStatus.serializer())

    const val FAILURE_COOLDOWN_MS = 30_000L

    /** How long a message waits for servers that were already connecting when it started. */
    const val CONNECT_GRACE_MS = 3_000L

    /** Hard budget for one lazy (workspace/plugin) server connect during dispatch. */
    const val PER_SERVER_CONNECT_BUDGET_MS = 10_000L

    /** Hard aggregate budget for all lazy server connects during one dispatch. */
    const val TOTAL_CONNECT_BUDGET_MS = 15_000L

    /** A server that just failed is not retried at full cost on the next message. */
    const val NEGATIVE_CACHE_MS = 60_000L

    /** Workspace/plugin connections stay warm across runs this long after last use. */
    const val IDLE_TTL_MS = 300_000L

    fun negativeCached(lastFailedAtMs: Long?, nowMs: Long): Boolean =
        lastFailedAtMs != null && nowMs - lastFailedAtMs < NEGATIVE_CACHE_MS

    /**
     * How long one connect attempt may take, separate from how long a
     * message waits for it. Package runners download and install on first
     * run, which routinely exceeds the dispatch budget on device. Killing
     * them at 10s mid download leaves the npm cache incomplete, so every
     * retry restarts the download and dies again.
     */
    fun handshakeTimeoutMs(config: McpServerConfig): Long {
        if (config.isRemote) return 10_000L
        val command = config.command.substringAfterLast('/').lowercase()
        val runner = command in setOf("npx", "uvx", "bunx") ||
            (command in setOf("pnpm", "yarn") && config.args.firstOrNull() == "dlx") ||
            (command == "npm" && config.args.firstOrNull() in setOf("exec", "x"))
        return if (runner || McpLaunchRepair.needsInstall(config)) 180_000L else 30_000L
    }

    fun isPackageRunner(config: McpServerConfig): Boolean =
        !config.isRemote && handshakeTimeoutMs(config) == 180_000L

    data class BudgetOutcome<T>(val value: T?, val timedOut: Boolean)

    /**
     * Runs connect [tasks] in parallel. Each task gets [perTaskMs]; the whole
     * batch gets [totalMs]. Stragglers are cancelled and reported as timed
     * out instead of holding dispatch hostage, so aggregate pre-dispatch cost
     * is capped no matter how many servers are configured.
     */
    suspend fun <T> connectWithBudgets(
        tasks: List<suspend () -> T?>,
        perTaskMs: Long = PER_SERVER_CONNECT_BUDGET_MS,
        totalMs: Long = TOTAL_CONNECT_BUDGET_MS,
    ): List<BudgetOutcome<T>> = coroutineScope {
        val results = java.util.concurrent.ConcurrentHashMap<Int, T>()
        val perTaskTimedOut = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val deferreds = tasks.mapIndexed { index, task ->
            async {
                var completed = false
                val value = withTimeoutOrNull(perTaskMs) { task().also { completed = true } }
                if (!completed) perTaskTimedOut += index
                if (value != null) results[index] = value
                value
            }
        }
        val finished = withTimeoutOrNull(totalMs) { deferreds.awaitAll(); true } == true
        if (!finished) deferreds.forEach { it.cancel() }
        tasks.indices.map { index ->
            val value = results[index]
            BudgetOutcome(
                value,
                timedOut = value == null && (index in perTaskTimedOut || !deferreds[index].isCompleted),
            )
        }
    }

    /**
     * Waits up to [graceMs] for connects already under way, so tools that are a moment
     * away (app just opened, server just enabled) still reach the message. Returns
     * whether they all finished; a slow or dead server never holds a message longer.
     */
    suspend fun awaitInFlight(jobs: Collection<kotlinx.coroutines.Job>, graceMs: Long = CONNECT_GRACE_MS): Boolean =
        jobs.isEmpty() || kotlinx.coroutines.withTimeoutOrNull(graceMs) { jobs.joinAll(); true } == true

    /**
     * Enabled servers to warm at startup and on foreground. A server that
     * has never connected yet (just installed, first launch after adding
     * it, or a background process start with no activity) warms too;
     * unsupported servers stay down until manually retried.
     */
    fun candidates(
        servers: List<McpServerConfig>,
        stored: Map<String, McpStoredStatus>,
    ): List<McpServerConfig> = servers.filter {
        it.enabled && stored[it.name]?.unsupportedReason.isNullOrBlank()
    }

    /**
     * Whether a disconnected global server should be reconnected in the background.
     * Servers awaiting OAuth stay paused until the user signs in, and recent failures
     * cool down so repeated prompts or app resumes do not hammer a down endpoint.
     */
    fun shouldAttemptBackgroundConnect(
        enabled: Boolean,
        isAlive: Boolean,
        statusState: String?,
        lastFailedAtMs: Long?,
        nowMs: Long,
        cooldownMs: Long = FAILURE_COOLDOWN_MS,
        force: Boolean = false,
    ): Boolean {
        if (!enabled || isAlive) return false
        if (force) return true
        if (statusState == "auth") return false
        if (lastFailedAtMs != null && nowMs - lastFailedAtMs < cooldownMs) return false
        return true
    }

    fun parseStored(text: String): Map<String, McpStoredStatus> =
        runCatching { json.decodeFromString(mapSerializer, text) }.getOrDefault(emptyMap())

    fun serializeStored(stored: Map<String, McpStoredStatus>): String =
        json.encodeToString(mapSerializer, stored)
}
