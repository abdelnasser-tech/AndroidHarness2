package com.androidharness.app.tools.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.androidharness.app.data.KeyStoreManager
import com.androidharness.app.data.env.EnvState
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolFailure
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Global server list persisted to filesDir/mcp-servers.json, like BgProcessStore.
 * Supports stdio servers (spawned as app-tier children) and remote http/sse
 * servers, including the MCP OAuth 2.1 flow: a 401 during connect flips the
 * server to the "auth" state, [startAuthentication] runs discovery +
 * dynamic client registration and returns the browser URL, and
 * [completeAuthentication] finishes the PKCE exchange from the redirect.
 */
class McpManager(
    private val context: Context,
    private val linuxEnv: LinuxEnvironmentManager,
    private val keys: KeyStoreManager,
    private val codeGraph: com.androidharness.app.data.env.CodeGraphManager? = null,
    private val configuration: com.androidharness.app.config.HarnessConfigRepository? = null,
    private val jadx: com.androidharness.app.data.env.JadxManager? = null,
    private val jadxEnabled: () -> Boolean = { false },
) {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val storeFile = File(context.filesDir, "mcp-servers.json")
    private val ioLock = Mutex()
    private val httpClient = mcpHttpClient()

    private val _configTampered = MutableStateFlow(false)
    /**
     * True when mcp-servers.json failed its integrity check (edited out-of-band
     * or corrupted) and its contents were refused. Re-saving any server clears it.
     */
    val configTampered: StateFlow<Boolean> = _configTampered

    private val _configIntegrityDegraded = MutableStateFlow(false)
    /**
     * True when AndroidKeyStore was unavailable so mcp-servers.json could
     * not be integrity-verified (accepted unverified, never silently:
     * Settings/Troubleshooting surface it as an MCP issue).
     */
    val configIntegrityDegraded: StateFlow<Boolean> = _configIntegrityDegraded

    private val _servers = MutableStateFlow<List<McpServerConfig>>(loadServers())
    val servers: StateFlow<List<McpServerConfig>> = _servers

    private val _statuses = MutableStateFlow<Map<String, McpServerStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, McpServerStatus>> = _statuses

    private val connections = HashMap<String, McpConnection>()
    private val workspaceLeases = HashMap<String, MutableSet<String>>()
    private val workspaceUsers = HashMap<String, Int>()

    /** Idle-close timers for workspace/plugin connections kept warm across runs. */
    private val idleJobs = HashMap<String, Job>()

    /**
     * Project/plugin servers stay connected across runs with an idle TTL, so
     * consecutive messages do not respawn npx/python servers every turn. The
     * connection identity includes workspace and config hash, so a workspace
     * switch or config change idles the old identity out on its own.
     */
    fun releaseWorkspaceTools(leaseId: String) {
        val idle = mutableListOf<String>()
        synchronized(connections) {
            workspaceLeases.remove(leaseId).orEmpty().forEach { name ->
                val remaining = (workspaceUsers[name] ?: 1) - 1
                if (remaining > 0) workspaceUsers[name] = remaining
                else {
                    workspaceUsers.remove(name)
                    idle += name
                }
            }
        }
        idle.forEach { name ->
            synchronized(idleJobs) { idleJobs.remove(name) }?.cancel()
            val job = scope.launch {
                kotlinx.coroutines.delay(McpReconnectPolicy.IDLE_TTL_MS)
                val conn = synchronized(connections) {
                    if (workspaceUsers[name] == null) connections.remove(name) else null
                }
                if (conn != null) {
                    conn.close()
                    _statuses.update { it - name }
                    android.util.Log.i("HarnessDispatch", "mcp idle-close serverHash=${name.hashCode().toString(16)} ttlMs=${McpReconnectPolicy.IDLE_TTL_MS}")
                }
                synchronized(idleJobs) { idleJobs.remove(name) }
            }
            synchronized(idleJobs) { idleJobs[name] = job }
        }
    }
    private fun retainWorkspaceTool(leaseId: String, name: String) {
        synchronized(idleJobs) { idleJobs.remove(name) }?.cancel()
        synchronized(connections) {
            if (workspaceLeases.getOrPut(leaseId) { mutableSetOf() }.add(name))
                workspaceUsers[name] = (workspaceUsers[name] ?: 0) + 1
        }
    }

    /** Serializes connection creation per server so a startup reconnect and
     * an early run cannot spawn two processes for the same name. */
    private val connectLocks = HashMap<String, Mutex>()
    private fun lockFor(name: String): Mutex =
        synchronized(connectLocks) { connectLocks.getOrPut(name) { Mutex() } }

    /** Background connects under way, one per server, so nudges never pile up and a message can wait briefly. */
    private val connectingInFlight = ConcurrentHashMap<String, Job>()
    /** Connects a message already waited on, so one slow attempt delays at most one message. */
    private val graceSpent = ConcurrentHashMap.newKeySet<Job>()
    /** Timestamp of each server's last failed connect attempt, for background backoff. */
    private val lastFailedAt = ConcurrentHashMap<String, Long>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        /** Tight handshake ceiling for remote HTTP/SSE MCP servers so down endpoints fail fast. */
        internal const val REMOTE_HANDSHAKE_TIMEOUT_MS = 10_000L
    }

    /** "Connected at least once" markers, kept so a restart can reconnect. */
    private val statusFile = File(context.filesDir, "mcp-status.json")
    private var storedStatuses: Map<String, McpStoredStatus> =
        runCatching { McpReconnectPolicy.parseStored(statusFile.readText()) }.getOrDefault(emptyMap())

    init {
        // Unsupported servers keep their plain reason across restarts and
        // are never auto-retried; a manual retry or config change clears it.
        _statuses.value = storedStatuses
            .filterValues { it.unsupportedReason.isNotBlank() }
            .mapValues { (_, status) -> McpServerStatus("unsupported", error = status.unsupportedReason) }
        autoReconnect()
    }

    private fun persistStored() {
        runCatching { statusFile.writeText(McpReconnectPolicy.serializeStored(storedStatuses)) }
    }

    private fun unsupportedReason(name: String): String? =
        storedStatuses[name]?.unsupportedReason?.takeIf(String::isNotBlank)

    private fun recordUnsupported(name: String, reason: String) {
        val previous = storedStatuses[name] ?: McpStoredStatus()
        storedStatuses = storedStatuses + (name to previous.copy(
            unsupportedReason = reason, unsupportedAtMs = System.currentTimeMillis()))
        persistStored()
        lastFailedAt.remove(name)
        _statuses.update { it + (name to McpServerStatus("unsupported", error = reason)) }
    }

    private fun clearUnsupported(name: String) {
        val previous = storedStatuses[name] ?: return
        if (previous.unsupportedReason.isBlank()) return
        storedStatuses = if (previous.connectedAtMs > 0) {
            storedStatuses + (name to previous.copy(unsupportedReason = "", unsupportedAtMs = 0))
        } else storedStatuses - name
        persistStored()
    }

    /** resource_metadata URLs from each server's last 401 challenge. */
    private val authChallenges = ConcurrentHashMap<String, String>()

    private data class PendingAuth(
        val serverName: String,
        val serverUrl: String,
        /** Config digest at flow start; any config edit aborts completion. */
        val configBinding: String,
        val state: String,
        val verifier: String,
        val context: McpOAuthContext,
        val createdAtMs: Long = System.currentTimeMillis(),
    )
    @Volatile private var pendingAuth: PendingAuth? = null

    /** Identity-guarded clear: an old flow finishing/failing must never
     *  null a newer flow's pendingAuth. All pendingAuth writes go through
     *  synchronized(this@McpManager); this is the only clear path. */
    private fun clearPendingAuth(expected: PendingAuth) {
        synchronized(this@McpManager) { if (pendingAuth === expected) pendingAuth = null }
    }
    private val oauthMutexes = HashMap<String, Mutex>()

    private fun loadServers(): List<McpServerConfig> {
        if (!storeFile.exists()) return emptyList()
        val text = runCatching { storeFile.readText() }.getOrNull() ?: return emptyList()
        val parsed = runCatching { json.decodeFromString<List<McpServerConfig>>(text) }.getOrNull()
        // Integrity: the .hmac sidecar is written only by the app alongside each
        // save. A mismatch means the file was edited out-of-band or corrupted,
        // refuse the contents loudly instead of spawning whatever it now defines.
        val expected = computeConfigHmac(text.toByteArray())
        val stored = runCatching { configHmacFile().readText().trim() }.getOrNull()
        // The sidecar has existed since this fork's first commit, so an
        // existing config with a missing sidecar is tampering (modify the
        // JSON, delete the .hmac, get re-signed), never a legacy bootstrap.
        // Bootstrap happens only when persist() creates a brand-new config.
        when (McpConfigIntegrity.decide(stored, expected)) {
            McpConfigIntegrity.Decision.TAMPERED -> {
                runCatching {
                    storeFile.delete()
                    configHmacFile().delete()
                }
                _configTampered.value = true
                return emptyList()
            }
            McpConfigIntegrity.Decision.DEGRADED -> _configIntegrityDegraded.value = true
            McpConfigIntegrity.Decision.VERIFIED -> Unit
        }
        return parsed ?: emptyList()
    }

    private suspend fun persist(list: List<McpServerConfig>) {
        _servers.value.filter { previous -> list.none { it == previous } }.forEach { disconnect(it.name) }
        _servers.value = list
        ioLock.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(storeFile.parentFile, storeFile.name + ".tmp")
                    tmp.writeText(json.encodeToString(list))
                    tmp.renameTo(storeFile)
                    val signature = computeConfigHmac(storeFile.readBytes())
                    if (signature != null) {
                        configHmacFile().writeText(signature)
                        _configIntegrityDegraded.value = false
                    } else {
                        _configIntegrityDegraded.value = true
                    }
                }
            }
        }
        // An app-side save re-establishes integrity after any tamper refusal.
        _configTampered.value = false
    }

    private fun configHmacFile() = File(storeFile.parentFile, storeFile.name + ".hmac")

    /**
     * HMAC-SHA256 over the config bytes, keyed by a non-exportable AndroidKeyStore
     * key. Null when Keystore is unavailable, verification then degrades to
     * accept, never to bricking the server list.
     */
    private fun computeConfigHmac(data: ByteArray): String? = runCatching {
        val key = runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey("mcp_config_hmac", null) as? javax.crypto.SecretKey) ?: run {
                val gen = javax.crypto.KeyGenerator.getInstance("HmacSHA256", "AndroidKeyStore")
                gen.init(
                    android.security.keystore.KeyGenParameterSpec.Builder(
                        "mcp_config_hmac",
                        android.security.keystore.KeyProperties.PURPOSE_SIGN or
                            android.security.keystore.KeyProperties.PURPOSE_VERIFY,
                    ).setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256).build(),
                )
                gen.generateKey()
            }
        }.getOrNull() ?: return@runCatching null
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(key)
        android.util.Base64.encodeToString(mac.doFinal(data), android.util.Base64.NO_WRAP)
    }.getOrNull()

    suspend fun importDisabledServers(configs: List<McpServerConfig>) = ioLock.withLock {
        withContext(Dispatchers.IO) {
            val names = _servers.value.map { it.name }.toMutableSet()
            val imported = configs.map { config ->
                var name = config.name + " (restored)"
                var suffix = 2
                while (name in names) name = config.name + " (restored ${suffix++})"
                names.add(name)
                config.copy(name = name, enabled = false)
            }
            val list = _servers.value + imported
            val bytes = json.encodeToString(list).toByteArray(Charsets.UTF_8)
            val signature = computeConfigHmac(bytes) ?: error("Cannot protect restored MCP configuration.")
            val atomic = android.util.AtomicFile(storeFile)
            val stream = atomic.startWrite()
            try {
                stream.write(bytes)
                atomic.finishWrite(stream)
            } catch (e: Exception) {
                atomic.failWrite(stream)
                throw e
            }
            configHmacFile().writeText(signature)
            _servers.value = list
            _configTampered.value = false
        }
    }

    suspend fun addServer(config: McpServerConfig) {
        // Tokens are bound to the exact config digest they were minted
        // for: re-adding a name with a different endpoint (paste collision,
        // URL/path/transport/header edit) must not send the previous
        // server's bearer/refresh token to the new configuration, and a
        // legacy unbound record is purged for one re-authentication.
        val stored = loadOAuthState(config.name)
        if (stored != null && !McpOAuth.stateUsableFor(stored, config)) {
            keys.removeMcpOAuthState(config.name)
            authChallenges.keys.removeIf { it.startsWith(config.name + "\n") }
            if (config.isRemote) {
                _statuses.update {
                    it + (config.name to McpServerStatus(
                        "auth",
                        error = "Sign-in needs to be renewed because this server's " +
                            "configuration changed. Tap Authenticate to reconnect your account.",
                        needsAuth = true,
                    ))
                }
            }
        }
        // A live connection still dials the OLD config; replacing the
        // endpoint (or disabling) must drop it, or tools would keep
        // executing against the previous server under the new name.
        val previous = _servers.value.firstOrNull { it.name == config.name }
        if (previous != null && (previous.grantBinding() != config.grantBinding() || !config.enabled)) {
            disconnect(config.name)
        }
        persist(_servers.value.filterNot { it.name == config.name } + config)
        lastFailedAt.remove(config.name)
        clearUnsupported(config.name)
        if (config.enabled) connectInBackground(config, force = true)
    }

    suspend fun removeServer(name: String) {
        synchronized(this@McpManager) {
            if (pendingAuth?.serverName == name) pendingAuth = null
        }
        disconnect(name)
        lastFailedAt.remove(name)
        keys.removeMcpOAuthState(name)
        authChallenges.keys.removeIf { it.startsWith(name + "\n") }
        persist(_servers.value.filterNot { it.name == name })
        storedStatuses = storedStatuses - name
        runCatching { statusFile.writeText(McpReconnectPolicy.serializeStored(storedStatuses)) }
    }

    suspend fun setServerEnabled(name: String, enabled: Boolean) {
        persist(_servers.value.map { if (it.name == name) it.copy(enabled = enabled) else it })
        if (enabled) {
            lastFailedAt.remove(name)
            clearUnsupported(name)
            _servers.value.firstOrNull { it.name == name }?.let { connectInBackground(it, force = true) }
        }
    }

    fun disconnect(name: String) {
        synchronized(idleJobs) { idleJobs.remove(name) }?.cancel()
        synchronized(connections) { connections.remove(name) }?.close()
        _statuses.update { it - name }
    }

    private fun onConnectionLost(name: String) {
        synchronized(connections) { connections.remove(name) }?.close()
        lastFailedAt[name] = System.currentTimeMillis()
        _statuses.update { it + (name to McpServerStatus("failed", error = "Connection lost")) }
    }

    /** Returns the cached connection if alive, otherwise evicts any dead instance without blocking. */
    private fun liveConnection(name: String): McpConnection? {
        val stale = synchronized(connections) {
            val existing = connections[name] ?: return null
            if (existing.isAlive) return existing
            connections.remove(name)
        }
        stale?.close()
        _statuses.update { current ->
            if (current[name]?.state == "connected") current + (name to McpServerStatus("failed", error = "Connection lost"))
            else current
        }
        return null
    }

    fun disconnectAll() {
        synchronized(idleJobs) { idleJobs.values.toList().also { idleJobs.clear() } }.forEach { it.cancel() }
        synchronized(connections) { connections.values.toList() }.forEach { it.close() }
        synchronized(connections) { connections.clear() }
        _statuses.value = emptyMap()
    }

    /** Server status snapshot for Settings; entries exist once a connect was attempted. */
    fun statusFor(name: String): McpServerStatus? = _statuses.value[name]

    /** Per-workspace `.harness/mcp.json` configs (ecosystem-standard format). */
    fun configuration(workspace: WorkspaceFs): com.androidharness.app.config.HarnessConfig =
        configuration?.load(workspace) ?: com.androidharness.app.config.HarnessConfigLoader().load(workspace)

    fun workspaceConfigs(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): List<McpServerConfig> {
        val node = workspace.resolve(McpNames.WORKSPACE_CONFIG)
        val legacy = if (node.exists && node.isFile) McpConfigParser.parse(node.readText()) else emptyList()
        return legacy.filterNot { old -> snapshot.servers.any { it.name.equals(old.name, true) } } + snapshot.servers
    }

    /** The name errors and statuses show: a plugin's own server name, never a qualified internal id. */
    private fun displayName(config: McpServerConfig, snapshot: com.androidharness.app.config.HarnessConfig? = null): String =
        snapshot?.serverSources?.get(config.name)?.name?.takeIf(String::isNotBlank)
            ?: McpProvisioning.displayName(config.name)

    /** Grant-binding fragment for SSH-forwarded stdio: same config on another host is another endpoint. */
    private fun sshBinding(remote: com.androidharness.app.workspace.SshFs?): String =
        remote?.let { "ssh:${it.location.connectionId}:${it.location.root}" }.orEmpty()

    fun workspaceConnectionName(workspace: WorkspaceFs, config: McpServerConfig): String =
        config.name + "_ws_" + sha256(workspace.displayPath + config.deviceLocal + json.encodeToString(McpServerConfig.serializer(), config)).take(12)

    // --- Workspace trust (security-battery D1) ----------------------------------

    /** Approvals from before per-item trust: workspace path plus a hash of all its config text. */
    private val approvalsFile = File(context.filesDir, "mcp-approvals.json")
    private val workspaceApprovals: Map<String, Long> =
        runCatching {
            json.decodeFromString<Map<String, Long>>(approvalsFile.readText())
        }.getOrDefault(emptyMap())

    private val trustFile = File(context.filesDir, "mcp-trust.json")
    private val trustLock = Any()
    private var trustRecords: Map<String, WorkspaceTrustRecord> =
        runCatching {
            json.decodeFromString<Map<String, WorkspaceTrustRecord>>(trustFile.readText())
        }.getOrDefault(emptyMap())
    private val _trustRevision = MutableStateFlow(0)
    /** Bumps whenever any workspace's trust mode or approvals change. */
    val trustRevision: StateFlow<Int> = _trustRevision

    private fun sha256(text: String): String = WorkspaceTrust.sha256(text)

    /** Stable key for a workspace's current config content: path plus content hash. */
    private fun approvalKey(workspace: WorkspaceFs, configText: String): String =
        "${trustKey(workspace)}:${sha256(configText)}"

    private fun trustKey(workspace: WorkspaceFs): String = workspace.shellRoot?.absolutePath ?: workspace.displayPath

    private fun workspaceConfigText(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig): String? {
        val node = workspace.resolve(McpNames.WORKSPACE_CONFIG)
        val legacy = if (node.exists && node.isFile) node.readText() else null
        if (!snapshot.present) return legacy
        // Bind resolved transport settings as well: changing a secret/file substitution invalidates approval.
        val transports = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(McpServerConfig.serializer()), snapshot.servers)
        return legacy.orEmpty() + "\nHarness configuration\n" + snapshot.trustPayload + "\n" + sha256(transports)
    }

    private fun saveTrust(workspace: WorkspaceFs, record: WorkspaceTrustRecord) {
        synchronized(trustLock) {
            trustRecords = trustRecords + (trustKey(workspace) to record)
            runCatching {
                val tmp = File(trustFile.parentFile, trustFile.name + ".tmp")
                tmp.writeText(json.encodeToString(MapSerializer(String.serializer(), WorkspaceTrustRecord.serializer()), trustRecords))
                tmp.renameTo(trustFile)
            }
        }
        _trustRevision.update { it + 1 }
    }

    /** Everything this workspace can run: its servers, plugins, language servers and bin folders. */
    fun trustItems(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): List<TrustItem> =
        WorkspaceTrust.items(workspaceConfigs(workspace, snapshot), snapshot, workspace.shellRoot)

    /** The trust mode and approvals saved for this workspace. */
    fun trustRecord(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): WorkspaceTrustRecord {
        synchronized(trustLock) { trustRecords[trustKey(workspace)] }?.let { return it }
        // An approval from before per-item trust still covers today's exact config, so updating never asks again.
        val legacy = workspaceConfigText(workspace, snapshot)?.let { workspaceApprovals.containsKey(approvalKey(workspace, it)) } == true
        if (!legacy) return WorkspaceTrustRecord()
        return WorkspaceTrust.approve(WorkspaceTrustRecord(), trustItems(workspace, snapshot), System.currentTimeMillis())
            .also { saveTrust(workspace, it) }
    }

    /** Servers and plugins that are new or changed and wait for the user's answer. */
    fun pendingTrustItems(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): List<TrustItem> =
        WorkspaceTrust.pending(trustItems(workspace, snapshot), trustRecord(workspace, snapshot))

    /** True when nothing in this workspace waits for approval. */
    fun isWorkspaceApproved(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): Boolean =
        pendingTrustItems(workspace, snapshot).isEmpty()

    /** The configuration a run may use: only the servers, plugins, language servers and bin folders the user trusts. */
    fun approvedConfiguration(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): com.androidharness.app.config.HarnessConfig {
        val record = trustRecord(workspace, snapshot)
        val keys = trustItems(workspace, snapshot).filter { WorkspaceTrust.approved(it, record) }.map { it.key }.toSet()
        return WorkspaceTrust.restrict(snapshot, keys)
    }

    /** Changes whenever anything runnable in the workspace changes, so a stale dialog cannot approve newer code. */
    fun approvalFingerprint(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): String =
        WorkspaceTrust.fingerprint(trustItems(workspace, snapshot))

    /** Approves the items named by [keys] at their current content, or every item when [keys] is null. */
    fun approveWorkspace(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace), keys: Set<String>? = null) {
        val items = trustItems(workspace, snapshot).filter { keys == null || it.key in keys }
        saveTrust(workspace, WorkspaceTrust.approve(trustRecord(workspace, snapshot), items, System.currentTimeMillis()))
    }

    /** Remembers the items named by [keys] as not allowed, so they stop asking until they change. */
    fun declineWorkspace(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace), keys: Set<String>) {
        val items = trustItems(workspace, snapshot).filter { it.key in keys }
        if (items.isNotEmpty()) saveTrust(workspace, WorkspaceTrust.decline(trustRecord(workspace, snapshot), items, System.currentTimeMillis()))
    }

    /** Forgets every answer for this workspace, so each server and plugin asks again. The trust mode stays. */
    fun forgetWorkspaceAnswers(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)) {
        val record = trustRecord(workspace, snapshot)
        saveTrust(workspace, WorkspaceTrust.forget(record, record.items.keys + record.declined.keys, System.currentTimeMillis()))
    }

    /** Pending items with whether each one is new or changed. */
    fun trustPrompts(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)): List<TrustPrompt> {
        val record = trustRecord(workspace, snapshot)
        return WorkspaceTrust.pending(trustItems(workspace, snapshot), record).map { TrustPrompt(it, WorkspaceTrust.state(it, record)) }
    }

    fun setTrustMode(workspace: WorkspaceFs, mode: WorkspaceTrustMode, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace)) {
        saveTrust(workspace, trustRecord(workspace, snapshot).copy(mode = mode, updatedAt = System.currentTimeMillis()))
    }

    /**
     * Tools for the next run: enabled global servers plus the workspace file's
     * servers (workspace wins on name collisions). Servers that fail to
     * connect are skipped with a recorded status; they never block the run.
     *
     * Workspace-file servers only connect after the user approved this exact
     * config content (security-battery D1): a cloned repo's mcp.json never
     * spawns commands until a chat dialog says so. Global servers are
     * unaffected by the gate.
     */
    suspend fun activeTools(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace), permissionMode: com.androidharness.app.agent.PermissionMode = com.androidharness.app.agent.PermissionMode.FULL_AUTO, leaseId: String? = null): List<Tool> =
        activeToolsWithStatus(workspace, snapshot, permissionMode, leaseId).first

    /** Tools plus catalog completeness: false when an enabled server is still connecting. */
    suspend fun activeToolsWithStatus(workspace: WorkspaceFs, snapshot: com.androidharness.app.config.HarnessConfig = configuration(workspace), permissionMode: com.androidharness.app.agent.PermissionMode = com.androidharness.app.agent.PermissionMode.FULL_AUTO, leaseId: String? = null): Pair<List<Tool>, Boolean> {
        var catalogComplete = true
        val global = _servers.value.filter { it.enabled }
        val record = trustRecord(workspace, snapshot)
        val items = trustItems(workspace, snapshot).associateBy { it.key }
        val (ws, held) = workspaceConfigs(workspace, snapshot).filter { it.enabled }
            .filter { ws -> global.none { it.name.equals(ws.name, ignoreCase = true) } }
            .partition { server -> items["server:${server.name}"]?.let { WorkspaceTrust.approved(it, record) } == true }
        // Record why a workspace tool is absent so Settings/health
        // surfaces the reason instead of a silent skip.
        held.forEach { server ->
            _statuses.update {
                it + (server.name to McpServerStatus(
                    "blocked",
                    error = if (record.mode == WorkspaceTrustMode.BLOCK_ALL) "This workspace is set to never run its own tools. Change it in Configuration settings."
                        else "Project tools need approval in chat or Configuration settings before they can run.",
                ))
            }
        }
        val configs = (global + ws).filter { server ->
            val startup = object : Tool {
                override val name = if (server.isRemote) "http_request" else "shell"
                override val description = "MCP startup"
                override val parametersSchema = kotlinx.serialization.json.JsonObject(emptyMap())
                override val isReadOnly = false
                override suspend fun execute(args: kotlinx.serialization.json.JsonObject, ctx: com.androidharness.app.tools.ToolContext) = error("Not executable")
            }
            val profile = snapshot.agents[snapshot.defaultAgent]
            val blocked = com.androidharness.app.config.ConfigToolPolicy.permission(snapshot, startup, permissionMode) == "deny" ||
                profile?.tools?.any { (rule, enabled) -> !enabled && com.androidharness.app.config.ConfigToolPolicy.matches(rule, startup) } == true
            if (blocked) _statuses.update { it + (server.name to McpServerStatus("blocked", error = "Project configuration blocks this server's startup.")) }
            !blocked
        }
        val tools = mutableListOf<Tool>()
        try {
            val automaticCommandsAllowed = permissionMode == com.androidharness.app.agent.PermissionMode.FULL_ACCESS ||
                snapshot.permissions.values.none { it in setOf("ask", "deny") }
            if (automaticCommandsAllowed) codeGraph?.agentTools(workspace)?.let { tools.addAll(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("CodeGraph", "MCP startup failed; keeping CLI tools available", e)
        }
        try {
            // JADX tools are not read-only, so approval gating applies per call.
            jadx?.agentTools(workspace, jadxEnabled)?.let { tools.addAll(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("JADX", "MCP startup failed; continuing without APK Analysis", e)
        }
        if (configs.isEmpty()) return tools.sortedBy { it.name } to catalogComplete

        val cwd = workspace.shellRoot ?: context.filesDir
        // Workspace-scoped and SSH-forwarded servers connect lazily on first use in parallel;
        // global app-side servers are maintained in the background so prompts never wait on them.
        data class LazyServer(
            val original: McpServerConfig,
            val config: McpServerConfig,
            val dir: File,
            val remote: com.androidharness.app.workspace.SshFs?,
            val displayName: String,
        )
        val lazyServers = mutableListOf<LazyServer>()
        // Global servers that were already connecting when this message started (app launch,
        // resume, just enabled). Worth a short wait; a server that failed recently is never here.
        val connecting = mutableListOf<Pair<McpServerConfig, Job>>()
        for (original in configs) {
            val remote = (workspace as? com.androidharness.app.workspace.SshFs)?.takeUnless { original.isRemote || original.deviceLocal }
            val isProject = ws.any { it.name == original.name }
            // An approved attempt now has its workspace-specific status; retire the earlier approval notice.
            if (isProject) _statuses.update { it - original.name }
            val identity = if (!isProject && remote == null) original.name else workspaceConnectionName(workspace, original)
            val config = original.copy(name = identity)
            if (isProject && leaseId != null) retainWorkspaceTool(leaseId, config.name)

            if (!isProject && remote == null) {
                val conn = liveConnection(original.name)
                if (conn != null) {
                    tools += conn.tools.map { info ->
                        McpToolAdapter(original.name, info, conn) { onConnectionLost(original.name) }
                    }
                } else {
                    connectingInFlight[original.name]
                        ?.takeIf { original.isRemote || linuxEnv.state.value is EnvState.Ready }
                        ?.takeIf { graceSpent.add(it) }
                        ?.let { connecting += original to it }
                    // Otherwise not live: leave it out of this message and nudge a background reconnect.
                    if (unsupportedReason(original.name) == null) catalogComplete = false
                    connectInBackground(original, force = false)
                }
            } else {
                val existing = liveConnection(config.name)
                if (existing != null) {
                    tools += existing.tools.map { info ->
                        McpToolAdapter(original.name, info, existing, sshBinding(remote)) { disconnect(config.name) }
                    }
                } else if (unsupportedReason(config.name) != null) {
                    // Terminal failure: never retried automatically, however
                    // many messages arrive. The status carries the reason.
                    _statuses.update {
                        it + (config.name to McpServerStatus("unsupported", error = unsupportedReason(config.name)))
                    }
                } else if (McpReconnectPolicy.negativeCached(lastFailedAt[config.name], System.currentTimeMillis())) {
                    // Dead a moment ago: do not pay the full connect cost again
                    // on this message. The status already records the failure.
                    catalogComplete = false
                    android.util.Log.i("HarnessDispatch", "mcp negative-cache skip serverHash=${original.name.hashCode().toString(16)}")
                } else {
                    val dir = McpLaunchRepair.rootOf(original)
                        ?: if (original.deviceLocal) context.filesDir else cwd
                    lazyServers += LazyServer(original, config, dir, remote, displayName(original, snapshot))
                }
            }
        }
        if (connecting.isNotEmpty()) {
            McpReconnectPolicy.awaitInFlight(connecting.map { it.second })
            for ((original, _) in connecting) {
                val conn = liveConnection(original.name) ?: continue
                tools += conn.tools.map { info ->
                    McpToolAdapter(original.name, info, conn) { onConnectionLost(original.name) }
                }
            }
        }
        if (lazyServers.isNotEmpty()) {
            // Detached connects: a message waits only the dispatch budget,
            // but the connect itself is never cancelled by that budget.
            // First run package downloads finish in the background and the
            // connection serves the next message instead of dying at 10s
            // mid download on every attempt.
            val jobs = lazyServers.map { target ->
                target to startDetachedConnect(target.config, target.dir, target.remote, target.displayName)
            }
            kotlinx.coroutines.withTimeoutOrNull(McpReconnectPolicy.TOTAL_CONNECT_BUDGET_MS) {
                jobs.forEach { it.second.join() }
            }
            for ((target, job) in jobs) {
                val conn = liveConnection(target.config.name)
                if (conn != null) {
                    tools += conn.tools.map { info ->
                        McpToolAdapter(target.original.name, info, conn, sshBinding(target.remote)) { disconnect(target.config.name) }
                    }
                } else if (!job.isCompleted) {
                    catalogComplete = false
                    _statuses.update {
                        it + (target.config.name to McpServerStatus(
                            "connecting",
                            error = if (McpReconnectPolicy.isPackageRunner(McpLaunchRepair.repair(target.config).config))
                                "First run may download the package. Tools appear on the next message."
                            else "Still connecting. Tools appear on the next message.",
                        ))
                    }
                }
            }
        }
        // Deterministic tool order: connect completion order must not change
        // the prompt prefix between turns.
        // Connecting globals that never came live also incomplete.
        if (connecting.any { liveConnection(it.first.name) == null &&
                unsupportedReason(it.first.name) == null }) catalogComplete = false
        return tools.sortedBy { it.name } to catalogComplete
    }

    /** Live connection if healthy; otherwise fresh connect (single attempt for remote/SSH, one cold-start retry for local stdio). */
    private suspend fun connectionFor(config: McpServerConfig, cwd: File, remote: com.androidharness.app.workspace.SshFs? = null, displayName: String = McpProvisioning.displayName(config.name)): McpConnection? =
        lockFor(config.name).withLock {
            synchronized(connections) { connections[config.name] }?.let { existing ->
                if (existing.isAlive) return@withLock existing
                synchronized(connections) { connections.remove(config.name) }
                existing.close()
            }
            val firstStart = System.currentTimeMillis()
            tryConnect(config, cwd, remote, displayName)?.let { connected ->
                synchronized(connections) { connections[config.name] = connected }
                return@withLock connected
            }
            if (config.isRemote || remote != null) return@withLock null
            // One retry for a fast cold-start crash only. A failure that ate
            // most of the connect budget (timeout or hang) is never retried,
            // so one dead server cannot cost double per message.
            if (System.currentTimeMillis() - firstStart >= McpReconnectPolicy.PER_SERVER_CONNECT_BUDGET_MS / 2) {
                return@withLock null
            }
            tryConnect(config, cwd, displayName = displayName)?.let { connected ->
                synchronized(connections) { connections[config.name] = connected }
                return@withLock connected
            }
            null
        }

    /** Starts a connect in the manager scope, tracked so callers never spawn duplicates. */
    private fun startDetachedConnect(
        config: McpServerConfig,
        cwd: File,
        remote: com.androidharness.app.workspace.SshFs? = null,
        displayName: String = McpProvisioning.displayName(config.name),
    ): Job {
        connectingInFlight[config.name]?.takeIf { it.isActive }?.let { return it }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                connectionFor(config, cwd, remote, displayName)
            } finally {
                connectingInFlight.remove(config.name, coroutineContext.job)
                graceSpent.remove(coroutineContext.job)
            }
        }
        val existing = connectingInFlight.putIfAbsent(config.name, job)
        if (existing != null) {
            job.cancel()
            return existing
        }
        job.start()
        return job
    }

    /** Manual retry for a workspace or plugin server, bypassing the negative cache. */
    fun retryWorkspaceServer(workspace: WorkspaceFs, config: McpServerConfig) {
        val identity = workspaceConnectionName(workspace, config)
        lastFailedAt.remove(identity)
        clearUnsupported(identity)
        disconnect(identity)
        _statuses.update { it + (identity to McpServerStatus("connecting")) }
        val cwd = McpLaunchRepair.rootOf(config)
            ?: if (config.deviceLocal) context.filesDir else workspace.shellRoot ?: context.filesDir
        val display = runCatching { displayName(config, configuration(workspace)) }
            .getOrDefault(McpProvisioning.displayName(config.name))
        startDetachedConnect(config.copy(name = identity), cwd, displayName = display)
    }

    /**
     * Non-blocking warm pass for enabled global servers: the app-side list
     * plus, when [workspace] is given, globally installed plugin servers
     * resolved for that workspace. Safe to call on app start and every
     * foreground; respects per-server failure cooldown and skips servers
     * already connected, connecting, unsupported, or awaiting OAuth.
     * Warming before a run is what keeps the tool snapshot stable: tools
     * that only connect during the first run appear on the second one and
     * change the prompt prefix between runs.
     */
    fun reconnectBackground(workspace: WorkspaceFs? = null) {
        McpReconnectPolicy.candidates(_servers.value, storedStatuses).forEach { config ->
            connectInBackground(config, force = false)
        }
        if (workspace != null) warmGlobalPluginServers(workspace)
    }

    /**
     * Warms globally installed plugin servers (context7, rea, …) for
     * [workspace] under the same identity a run would use, so the run
     * finds them live. Project-defined servers are not warmed: opening
     * the app must not spawn a repo's own commands. Trust approval,
     * enabled state, unsupported verdicts and the failure negative cache
     * all apply exactly as they do in [activeTools].
     */
    private fun warmGlobalPluginServers(workspace: WorkspaceFs) {
        scope.launch {
            val snapshot = runCatching { configuration(workspace) }.getOrNull() ?: return@launch
            val record = trustRecord(workspace, snapshot)
            val items = trustItems(workspace, snapshot).associateBy { it.key }
            val globalNames = _servers.value.filter { it.enabled }.map { it.name.lowercase() }.toSet()
            workspaceConfigs(workspace, snapshot)
                .filter { it.enabled }
                .filter { McpProvisioning.isGlobalSource(snapshot.serverSources[it.name]?.source.orEmpty()) }
                .filter { it.name.lowercase() !in globalNames }
                .filter { server -> items["server:${server.name}"]?.let { WorkspaceTrust.approved(it, record) } == true }
                .forEach { original ->
                    val identity = workspaceConnectionName(workspace, original)
                    if (liveConnection(identity) != null) return@forEach
                    if (unsupportedReason(identity) != null) return@forEach
                    if (McpReconnectPolicy.negativeCached(lastFailedAt[identity], System.currentTimeMillis())) return@forEach
                    if (connectingInFlight[identity]?.isActive == true) return@forEach
                    // Per server, so a stdio server waiting for the
                    // toolchain never blocks a remote one behind it. A
                    // stdio server spawned before the toolchain exists
                    // records a bogus failure; wait for Ready like the
                    // global background connect does.
                    scope.launch {
                        if (!original.isRemote) linuxEnv.state.first { it is EnvState.Ready }
                        val dir = McpLaunchRepair.rootOf(original)
                            ?: if (original.deviceLocal) context.filesDir
                            else workspace.shellRoot ?: context.filesDir
                        startDetachedConnect(
                            original.copy(name = identity), dir,
                            displayName = displayName(original, snapshot),
                        )
                    }
                }
        }
    }

    private fun connectInBackground(config: McpServerConfig, force: Boolean) {
        if (unsupportedReason(config.name) != null) return
        val alive = synchronized(connections) { connections[config.name]?.isAlive == true }
        val statusState = _statuses.value[config.name]?.state
        if (!McpReconnectPolicy.shouldAttemptBackgroundConnect(
                enabled = config.enabled,
                isAlive = alive,
                statusState = statusState,
                lastFailedAtMs = lastFailedAt[config.name],
                nowMs = System.currentTimeMillis(),
                force = force,
            )
        ) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!config.isRemote) {
                    linuxEnv.state.first { it is EnvState.Ready }
                }
                val current = _servers.value.firstOrNull { it.name == config.name }
                if (current == null || !current.enabled) return@launch
                connectionFor(current, context.filesDir)
            } finally {
                connectingInFlight.remove(config.name, coroutineContext.job)
                graceSpent.remove(coroutineContext.job)
            }
        }
        if (connectingInFlight.putIfAbsent(config.name, job) != null) {
            job.cancel()
            return
        }
        job.start()
    }

    /**
     * Records that this server connected successfully, but only for app-side
     * servers: workspace `.harness/mcp.json` entries must never earn an
     * auto-reconnect (they would spawn commands at startup, the D1 vector).
     */
    private fun recordConnected(name: String, toolCount: Int) {
        clearUnsupported(name)
        if (_servers.value.none { it.name == name }) return
        storedStatuses = storedStatuses + (name to McpStoredStatus(toolCount, System.currentTimeMillis()))
        persistStored()
    }

    /**
     * Startup warm: every enabled global server connects on its own after
     * the app dies or restarts, including one that has never connected
     * yet, so MCP tools are ready (and Settings shows real statuses)
     * before the first run instead of appearing on the next one. Remote
     * servers connect immediately; stdio servers wait for the toolchain
     * to be Ready, because connecting before bash exists would record a
     * bogus failure. Globally installed plugin servers warm on
     * foreground via [reconnectBackground], which knows the workspace.
     */
    private fun autoReconnect() {
        val candidates = McpReconnectPolicy.candidates(_servers.value, storedStatuses)
        candidates.forEach { config -> connectInBackground(config, force = true) }
    }

    private suspend fun tryConnect(rawConfig: McpServerConfig, cwd: File, remote: com.androidharness.app.workspace.SshFs? = null, displayName: String = McpProvisioning.displayName(rawConfig.name)): McpConnection? {
        // Launch repair already ran in the config loader, before trust
        // hashing, so the approved command is the command that runs.
        val config = rawConfig
        unsupportedReason(config.name)?.let { reason ->
            _statuses.update { it + (config.name to McpServerStatus("unsupported", error = reason)) }
            return null
        }
        if (remote == null) McpLaunchRepair.unsupportedReason(config)?.let { reason ->
            recordUnsupported(config.name, reason)
            return null
        }
        // Definitive registry 404 only; any other lookup outcome proceeds.
        if (remote == null) McpRegistryVerification.unsupportedReason(config)?.let { reason ->
            recordUnsupported(config.name, reason)
            return null
        }
        _statuses.update { it + (config.name to McpServerStatus("connecting")) }
        val conn = McpConnection(
            serverName = displayName,
            config = config,
            processFactory = { cwd2 ->
                if (remote == null) spawnStdio(config, cwd2, displayName) else {
                    val env = (McpProvisioning.envFor(config) + config.env).entries.joinToString(" ") { (k, v) ->
                        require(k.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment name" }
                        "$k=${v.shellQuoted()}"
                    }
                    val command = (listOf(config.command) + config.args).joinToString(" ") { it.shellQuoted() }
                    remote.connections.process(remote.location.connectionId, "env $env $command", remote.root)
                }
            },
            authHeader = { authHeaderFor(config) },
            handshakeTimeoutMs = McpReconnectPolicy.handshakeTimeoutMs(config),
            httpClient = httpClient,
        )
        try {
            conn.connect(cwd)
            lastFailedAt.remove(config.name)
            _statuses.update {
                it + (config.name to McpServerStatus("connected", toolCount = conn.tools.size))
            }
            recordConnected(config.name, conn.tools.size)
            return conn
        } catch (e: McpAuthRequiredException) {
            conn.close()
            lastFailedAt.remove(config.name)
            recordAuth(config, e)
            return null
        } catch (e: kotlinx.coroutines.CancellationException) {
            conn.close()
            throw e
        } catch (e: Exception) {
            conn.close()
            val terminal = McpFailurePolicy.terminalReason(e.message)
            if (terminal != null) recordUnsupported(config.name, terminal)
            else {
                lastFailedAt[config.name] = System.currentTimeMillis()
                _statuses.update {
                    it + (config.name to McpServerStatus("failed", error = redactError(config, e.message ?: "unknown error")))
                }
            }
            return null
        }
    }

    /** Records an OAuth challenge so Settings shows the Authenticate button. */
    private fun recordAuth(config: McpServerConfig, e: McpAuthRequiredException) {
        // Metadata is optional on a 401; ConcurrentHashMap cannot store null.
        // Forget any earlier URL so discovery falls back to this server's URL.
        // Keyed by name + exact config digest so a workspace/test server
        // sharing the name (or a same-origin path swap) cannot plant a
        // challenge for the global server (or vice versa).
        val key = config.name + "\n" + config.grantBinding()
        val metadataUrl = e.resourceMetadataUrl
        if (metadataUrl == null) authChallenges.remove(key)
        else authChallenges[key] = metadataUrl
        _statuses.update {
            it + (config.name to McpServerStatus(
                "auth",
                error = "Authorization required. Tap Authenticate to connect your account.",
                needsAuth = true,
            ))
        }
    }

    /**
     * Spawns a stdio server as an app-tier child via the same builder the
     * shell tool uses (linker-launched bash + Termux-prefix env), so plain
     * command names like `npx` or `python3` resolve. Stderr is captured by
     * the transport and surfaced in the failure status. Remote servers
     * never touch this.
     */
    private fun spawnStdio(
        config: McpServerConfig,
        cwd: File,
        displayName: String = McpProvisioning.displayName(config.name),
    ): Process {
        if (linuxEnv.bashExecutable() == null) {
            throw ToolFailure(
                "The MCP server '$displayName' needs node/python from the Linux environment. " +
                    "Install it in Settings → Terminal & environment first.",
            )
        }
        val commandLine = buildString {
            append(config.command.shellQuoted())
            config.args.forEach { append(' ').append(it.shellQuoted()) }
        }
        val pb = linuxEnv.shellProcessBuilder(commandLine)
        // npm 12 will not fetch a Git package spec unless this install
        // opts in; a user-approved plugin server launched as
        // `npx -y github:owner/repo` is that opt-in, scoped to this
        // process and to the spec on its own command line.
        McpProvisioning.envFor(config).forEach { (k, v) -> pb.environment()[k] = v }
        config.env.forEach { (k, v) -> pb.environment()[k] = v }
        val root = McpLaunchRepair.rootOf(config)
        if (root != null) {
            pb.environment().putIfAbsent("CLAUDE_PLUGIN_ROOT", root.absolutePath)
            pb.environment().putIfAbsent("PLUGIN_ROOT", root.absolutePath)
        }
        // Node children cannot exec app-private Termux binaries (W^X) and
        // do not inherit the bash shim functions, so spawn('npm') inside a
        // server died with EACCES. The preload routes npm/npx/node/sh and
        // other prefix binaries through linker64 for every Node MCP server.
        val commandName = config.command.substringAfterLast('/').lowercase()
        if (commandName in setOf("node", "nodejs", "npx", "npm", "sh", "bash") ||
            config.args.any { it.endsWith(".js") || it.endsWith(".mjs") || it.endsWith(".cjs") }
        ) {
            ensureNodePreload()?.let { preload ->
                val existing = pb.environment()["NODE_OPTIONS"].orEmpty()
                if (preload.absolutePath !in existing) {
                    val quoted = "\"" + preload.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
                    pb.environment()["NODE_OPTIONS"] =
                        (existing + " --require " + quoted).trim()
                }
            }
        }
        pb.directory(root?.takeIf { it.isDirectory } ?: cwd)
        return pb.start()
    }

    /** The generalized Node child-process preload, written once per content change. */
    private fun ensureNodePreload(): File? = runCatching {
        val file = File(context.filesDir, "node-child-preload.cjs")
        val content = com.androidharness.app.router.NineRouterNodeRuntime.preload(
            useLinker = android.os.Build.VERSION.SDK_INT >= 29,
        )
        synchronized(this) {
            if (!file.isFile || file.readText() != content) file.writeText(content)
        }
        file
    }.getOrNull()

    /**
     * Fresh connection for the Test-connection button. If the tested config matches
     * an enabled global server, the live connection is retained so chat can use it
     * immediately; otherwise it is closed when the test finishes.
     */
    suspend fun testConnection(rawConfig: McpServerConfig): Result<Int> = withContext(Dispatchers.IO) {
        val config = McpLaunchRepair.repair(rawConfig).config
        lastFailedAt.remove(config.name)
        clearUnsupported(config.name)
        McpLaunchRepair.unsupportedReason(config)?.let { reason ->
            recordUnsupported(config.name, reason)
            return@withContext Result.failure(IllegalStateException(reason))
        }
        McpRegistryVerification.unsupportedReason(config)?.let { reason ->
            recordUnsupported(config.name, reason)
            return@withContext Result.failure(IllegalStateException(reason))
        }
        _statuses.update { it + (config.name to McpServerStatus("connecting")) }
        val conn = McpConnection(
            serverName = McpProvisioning.displayName(config.name),
            config = config,
            processFactory = { cwd -> spawnStdio(config, cwd) },
            authHeader = { authHeaderFor(config) },
            handshakeTimeoutMs = McpReconnectPolicy.handshakeTimeoutMs(config),
            httpClient = httpClient,
        )
        var retained = false
        try {
            conn.connect(McpLaunchRepair.rootOf(config) ?: context.filesDir)
            val toolCount = conn.tools.size
            if (_servers.value.any { it == rawConfig && it.enabled }) {
                lockFor(config.name).withLock {
                    if (_servers.value.any { it == rawConfig && it.enabled }) {
                        val previous = synchronized(connections) { connections.put(config.name, conn) }
                        previous?.close()
                        retained = true
                    }
                }
            }
            _statuses.update {
                it + (config.name to McpServerStatus("connected", toolCount = toolCount))
            }
            // A successful Test counts as "connected before", so this server
            // starts reconnecting on future launches too.
            recordConnected(config.name, toolCount)
            Result.success(toolCount)
        } catch (e: McpAuthRequiredException) {
            recordAuth(config, e)
            Result.failure(e)
        } catch (e: Exception) {
            val terminal = McpFailurePolicy.terminalReason(e.message)
            if (terminal != null) recordUnsupported(config.name, terminal)
            else {
                lastFailedAt[config.name] = System.currentTimeMillis()
                _statuses.update {
                    it + (config.name to McpServerStatus("failed", error = redactError(config, e.message ?: "unknown error")))
                }
            }
            Result.failure(e)
        } finally {
            if (!retained) conn.close()
        }
    }

    // --- OAuth -------------------------------------------------------------------

    /**
     * Runs discovery + dynamic client registration and returns the browser
     * URL for the user to approve access. The PKCE verifier and state are
     * held in memory until [completeAuthentication] consumes the redirect.
     */
    suspend fun startAuthentication(name: String): Result<String> = withContext(Dispatchers.IO) {
        val config = _servers.value.firstOrNull { it.name == name }
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown MCP server '$name'"))
        val url = config.url
            ?: return@withContext Result.failure(IllegalArgumentException(
                "Only remote (http/sse) MCP servers can be authenticated; stdio servers " +
                    "get credentials from their env config.",
            ))
        runCatching {
            // Hijack pre-flight: the custom redirect scheme is unverified,
            // so any app can claim it and take the code+state redirect
            // (PKCE stops exchange, not disclosure/denial). If another
            // package resolves the exact redirect intent, refuse before
            // discovery/registration mints anything into the contested
            // flow, and name the claimant. Package visibility for this
            // query is declared in the manifest <queries> element; a
            // failed query must not block sign-in on its own.
            val redirectIntent = Intent(Intent.ACTION_VIEW, Uri.parse(McpOAuth.REDIRECT_URI))
                .addCategory(Intent.CATEGORY_DEFAULT)
                .addCategory(Intent.CATEGORY_BROWSABLE)
            val handlers = runCatching {
                context.packageManager.queryIntentActivities(redirectIntent, 0)
                    .map { it.activityInfo.packageName }
            }.getOrDefault(emptyList())
            McpOAuth.redirectHijackRefusal(
                McpOAuth.competingRedirectHandlers(handlers, context.packageName),
            )?.let { throw McpOAuthException(it) }
            val challenge = authChallenges[name + "\n" + config.grantBinding()]
            val ctx = McpOAuth.discover(httpClient, challenge, url)
                ?: throw McpOAuthException(
                    "The server did not advertise an OAuth provider. If it uses a static " +
                        "token instead, add it as a header (e.g. \"Authorization: Bearer …\") " +
                        "in the server's edit dialog.",
                )
            val registered = McpOAuth.registerClient(httpClient, ctx)
            if (!McpOAuth.validateContext(registered, url)) {
                throw McpOAuthException(
                    "The provider's OAuth endpoints failed validation; " +
                        "sign-in was not opened.",
                )
            }
            val state = McpOAuth.createState()
            val verifier = McpOAuth.createVerifier()
            synchronized(this@McpManager) {
                pendingAuth = PendingAuth(name, url, config.grantBinding(), state, verifier, registered)
            }
            McpOAuth.authorizationUrl(registered, state, McpOAuth.codeChallenge(verifier))
        }
    }

    /**
     * Consumes the browser redirect (androidharness2://mcp/oauth?code=…&state=…):
     * verifies state, exchanges the code with PKCE, stores the tokens, and
     * reconnects so the status flips to connected. Returns the server name.
     */
    suspend fun completeAuthentication(
        stateParam: String?,
        code: String?,
        error: String? = null,
        iss: String? = null,
    ): Result<String> =
        withContext(Dispatchers.IO) {
            // Single-use: atomically consume the pending flow on a state
            // match, before the code exchange, so a replayed or concurrent
            // redirect cannot exchange the same code twice. A state
            // mismatch does not consume it (a guessed redirect must not
            // kill the real flow), and the flow expires after 10 minutes.
            var stateMatched = false
            val pending = synchronized(this@McpManager) {
                val current = pendingAuth
                if (current != null && stateParam != null &&
                    java.security.MessageDigest.isEqual(
                        stateParam.toByteArray(Charsets.UTF_8),
                        current.state.toByteArray(Charsets.UTF_8),
                    )) {
                    pendingAuth = null
                    stateMatched = true
                }
                current
            } ?: return@withContext Result.failure(IllegalStateException(
                "No MCP authentication is in progress.",
            ))
            if (System.currentTimeMillis() - pending.createdAtMs > 10 * 60_000L) {
                clearPendingAuth(pending)
                return@withContext Result.failure(IllegalStateException(
                    "The authentication attempt expired. Start over with Authenticate.",
                ))
            }
            if (!stateMatched) {
                return@withContext Result.failure(IllegalStateException(
                    "The authentication response did not match this app (state mismatch). " +
                        "Start over with Authenticate.",
                ))
            }
            if (error != null) {
                clearPendingAuth(pending)
                return@withContext Result.failure(IllegalStateException(
                    "The provider returned an error (${error.take(64)}). " +
                        "Start over with Authenticate.",
                ))
            }
            if (code.isNullOrBlank()) {
                return@withContext Result.failure(IllegalStateException(
                    "The provider returned no authorization code (access was likely denied).",
                ))
            }
            if (!McpOAuth.redirectIssuerValid(pending.context, iss)) {
                clearPendingAuth(pending)
                return@withContext Result.failure(IllegalStateException(
                    "The authentication response came from a different provider " +
                        "than expected. Start over with Authenticate.",
                ))
            }
            runCatching {
                // The config may have been edited while the browser was
                // open; never exchange/store tokens for a changed config
                // (any endpoint/path/transport/header edit, not just origin).
                val current = _servers.value
                    .firstOrNull { it.name == pending.serverName }
                if (current == null ||
                    current.grantBinding() != pending.configBinding ||
                    McpOAuth.serverOrigin(current.url) !=
                    McpOAuth.serverOrigin(pending.serverUrl) ||
                    !McpOAuth.validateContext(pending.context, pending.serverUrl)
                ) {
                    throw McpOAuthException(
                        "The server configuration changed during sign-in. " +
                            "Start over with Authenticate.",
                    )
                }
                val tokens = McpOAuth.exchangeCode(httpClient, pending.context, code, pending.verifier)
                saveOAuthState(
                    pending.serverName,
                    McpOAuthState(
                        pending.context.copy(
                            clientSecret = null,
                            serverOrigin = McpOAuth.serverOrigin(pending.serverUrl),
                        ),
                        tokens.accessToken, tokens.refreshToken, tokens.expiresAtMs,
                        configBinding = pending.configBinding,
                    ),
                )
                clearPendingAuth(pending)
                // Reconnect eagerly so the UI reflects success without a run.
                _servers.value.firstOrNull { it.name == pending.serverName }?.let { config ->
                    disconnect(config.name)
                    connectionFor(config, context.filesDir)
                }
                pending.serverName
            }.onFailure { clearPendingAuth(pending) }
        }

    /**
     * Bearer token supplier for remote transports: the stored access token
     * while valid, otherwise one refresh attempt (guarded per server).
     */
    private suspend fun authHeaderFor(config: McpServerConfig): String? {
        val name = config.name
        val url = config.url ?: return null
        // Re-validate persisted state against the *current* config on every
        // use: tokens are bound to the exact config digest (full endpoint,
        // transport, headers), and a planted, legacy-unbound, or
        // config-swapped record is dropped instead of emitted or refreshed
        // unattended. The user re-authenticates once; nothing breaks silently
        // because the purge below surfaces the Authenticate state.
        fun validState(): McpOAuthState? {
            val state = loadOAuthState(name) ?: return null
            if (!McpOAuth.stateUsableFor(state, config)) {
                // Drop stale state only when this caller is the current
                // global server of that exact name and config; a workspace
                // identity or a test variant sharing the name just gets no
                // token, it must not destroy the real server's credentials.
                val global = _servers.value.firstOrNull { it.name == name }
                if (global != null && global.grantBinding() == config.grantBinding()) {
                    keys.removeMcpOAuthState(name)
                    authChallenges.keys.removeIf { it.startsWith(name + "\n") }
                    _statuses.update {
                        it + (name to McpServerStatus(
                            "auth",
                            error = "Sign-in needs to be renewed because this server's " +
                                "configuration changed. Tap Authenticate to reconnect your account.",
                            needsAuth = true,
                        ))
                    }
                }
                return null
            }
            return state
        }
        val state = validState() ?: return null
        if (state.accessTokenValid()) return "Bearer ${state.accessToken}"
        state.refreshToken ?: return null
        val mutex = synchronized(oauthMutexes) { oauthMutexes.getOrPut(name) { Mutex() } }
        return mutex.withLock {
            val current = validState() ?: return@withLock null
            if (current.accessTokenValid()) return@withLock "Bearer ${current.accessToken}"
            val refreshed = runCatching {
                McpOAuth.refreshTokens(
                    httpClient, current.context,
                    current.refreshToken ?: return@withLock null,
                )
            }.getOrNull() ?: return@withLock null
            // Config may have been swapped/removed during the refresh
            // round-trip; never save or emit tokens for a superseded config.
            val globalNow = _servers.value.firstOrNull { it.name == name }
            if (globalNow == null || globalNow.grantBinding() != config.grantBinding()) {
                return@withLock null
            }
            val updated = current.copy(
                context = current.context.copy(
                    clientSecret = null,
                    serverOrigin = McpOAuth.serverOrigin(url),
                ),
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken ?: current.refreshToken,
                expiresAtMs = refreshed.expiresAtMs,
            )
            saveOAuthState(name, updated)
            "Bearer ${updated.accessToken}"
        }
    }

    private fun loadOAuthState(name: String): McpOAuthState? = runCatching {
        keys.mcpOAuthState(name)?.let { json.decodeFromString<McpOAuthState>(it) }
    }.getOrNull()

    private fun saveOAuthState(name: String, state: McpOAuthState) {
        runCatching { keys.putMcpOAuthState(name, json.encodeToString(McpOAuthState.serializer(), state)) }
    }

    /**
     * Stderr can echo env secrets back; never surface them in Settings.
     * The raw failure is humanized first (no mangled connection id, no
     * npm debug-log path), then secrets are redacted from what remains.
     */
    private fun redactError(config: McpServerConfig, message: String): String {
        var out = com.androidharness.app.tools.SecretRedactor.redact(McpProvisioning.humanError(message))
        config.env.values.filter { it.length >= 4 }.forEach { out = out.replace(it, "[redacted]") }
        config.headers.values.filter { it.length >= 4 }.forEach { out = out.replace(it, "[redacted]") }
        // A server can echo the bearer/refresh token it was sent; the
        // shape-based redactor only catches Bearer/JWT/assignment forms,
        // so replace the exact stored values too.
        loadOAuthState(config.name)?.let { state ->
            listOfNotNull(state.accessToken, state.refreshToken, state.context.clientSecret)
                .filter { it.length >= 4 }
                .forEach { out = out.replace(it, "[redacted]") }
        }
        return out.take(800)
    }


    private fun String.shellQuoted(): String = "'" + replace("'", "'\\''") + "'"
}
