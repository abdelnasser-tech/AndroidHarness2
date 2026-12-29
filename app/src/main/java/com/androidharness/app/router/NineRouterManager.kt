package com.androidharness.app.router

import android.content.Context
import android.os.Build
import com.androidharness.app.data.ProviderRepository
import com.androidharness.app.data.SettingsRepository
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.llm.*
import com.androidharness.app.tools.SecretRedactor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

enum class NineRouterPhase { SETUP_LINUX, INSTALL, READY, INSTALLING_LINUX, INSTALLING, STARTING, RUNNING, STOPPING, UPDATING, UNINSTALLING, CONNECTING, REMOVING_PROVIDER }
data class NineRouterState(
    val phase: NineRouterPhase, val detail: String = "", val error: String? = null,
    val installedVersion: String? = null, val latestVersion: String? = null,
    val hasFiles: Boolean = false, val notice: String? = null,
    val checkingUpdate: Boolean = false, val autoStart: Boolean = false, val providerAdded: Boolean = false,
    val autoUpdate: Boolean = true, val pendingUpdate: String? = null,
    val updateDiagnostics: String? = null,
) {
    val busy get() = phase !in setOf(NineRouterPhase.SETUP_LINUX, NineRouterPhase.INSTALL, NineRouterPhase.READY, NineRouterPhase.RUNNING)
    val updateAvailable: Boolean get() {
        val current = installedVersion ?: return false
        val latest = latestVersion ?: return false
        return runCatching { NineRouterRelease.newer(latest, current) }.getOrDefault(false)
    }
}

/**
 * Pure decisions behind automatic 9Router updates, kept apart from IO so
 * they are unit-testable. The update itself is staged beside the running
 * server and only swapped in when no run is using the router, so an
 * automatic update never kills a run mid-request and never touches the
 * data directory that holds providers, accounts, and the API key.
 */
internal object NineRouterAutoUpdatePolicy {
    /** Automatic checks run at most this often; a known pending update bypasses it. */
    const val CHECK_INTERVAL_MS = 60 * 60 * 1000L
    /** After a failed automatic attempt, wait this long before trying again by itself. */
    const val FAILURE_BACKOFF_MS = 6 * 60 * 60 * 1000L
    /** While an update waits for the router to go idle, re-check this often. */
    const val IDLE_RETRY_MS = 60 * 1000L

    enum class Decision { UP_TO_DATE, UPDATE_NOW, DEFER_IN_USE, DISABLED, BACKOFF }

    fun checkDue(now: Long, lastCheck: Long, pendingUpdate: Boolean): Boolean =
        pendingUpdate || lastCheck <= 0 || now - lastCheck >= CHECK_INTERVAL_MS

    fun decide(
        installed: String?, latest: String?, autoUpdate: Boolean, inUse: Boolean,
        now: Long, lastFailure: Long,
    ): Decision {
        if (installed == null || latest == null) return Decision.UP_TO_DATE
        if (!runCatching { NineRouterRelease.newer(latest, installed) }.getOrDefault(false)) {
            return Decision.UP_TO_DATE
        }
        if (!autoUpdate) return Decision.DISABLED
        if (lastFailure > 0 && now - lastFailure < FAILURE_BACKOFF_MS) return Decision.BACKOFF
        return if (inUse) Decision.DEFER_IN_USE else Decision.UPDATE_NOW
    }
}

/** Only one lifecycle mutation runs at a time. Service lifetime is independent of Settings. */
class NineRouterManager(
    context: Context, private val linux: LinuxEnvironmentManager,
    private val acquire: () -> Unit, private val release: () -> Unit,
    private val providers: ProviderRepository, private val settings: SettingsRepository,
    /** True while a running chat or subagent is sending through this router. */
    private val routerInUse: suspend () -> Boolean = { false },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val root = File(context.filesDir, "9router")
    private val prefs = context.getSharedPreferences("nine_router", Context.MODE_PRIVATE)
    private val server get() = File(root, "node_modules/9router/app/custom-server.js")
    private val marker = File(root, ".installed")
    private var process: Process? = null
    private var working = false
    private var stopping = false
    private var outputReader: Job? = null
    private var idleRetry: Job? = null
    private val logState = MutableStateFlow("")
    val logs = logState.asStateFlow()
    private val mutable = MutableStateFlow(NineRouterState(idlePhase(), installedVersion = installedVersion(), autoStart = prefs.getBoolean("autoStart", false), hasFiles = root.exists(), latestVersion = prefs.getString("latestVersion", null),
        autoUpdate = prefs.getBoolean("autoUpdate", true), pendingUpdate = prefs.getString("pendingUpdate", null)))
    val state = mutable.asStateFlow()
    init { scope.launch { providers.providers.collect { list -> mutable.update { it.copy(providerAdded = list.any(::isRouterProvider)) } } } }
    fun installedVersion(): String? = marker.takeIf { it.isFile }?.let { runCatching { it.readText().trim() }.getOrNull() }
    private fun idlePhase() = when {
        process?.isAlive == true -> NineRouterPhase.RUNNING
        !linux.isReady -> NineRouterPhase.SETUP_LINUX
        !server.isFile || installedVersion() == null -> NineRouterPhase.INSTALL
        else -> NineRouterPhase.READY
    }
    fun refresh() = synchronized(this) { if (!working) mutable.update { it.copy(phase = idlePhase(), installedVersion = installedVersion(), hasFiles = root.exists()) } }
    private fun work(phase: NineRouterPhase, action: suspend () -> Unit) = synchronized(this) {
        if (working) return@synchronized
        working = true
        mutable.update { it.copy(phase = phase, detail = "", error = null, notice = null) }
        scope.launch {
            acquire()
            try { action() }
            catch (e: Exception) { mutable.update { if (it.error == null) it.copy(error = SecretRedactor.redact(e.message ?: "9Router could not complete this action.")) else it } }
            finally {
                synchronized(this@NineRouterManager) {
                    working = false
                    mutable.update { it.copy(phase = idlePhase(), installedVersion = installedVersion(), detail = "", hasFiles = root.exists()) }
                }
                release()
            }
        }
    }
    fun installLinux() = work(NineRouterPhase.INSTALLING_LINUX) {
        linux.install(linux.fullPackages, "9Router") { status -> mutable.update { it.copy(detail = listOfNotNull(status.phase.name.lowercase(), status.currentPackage).joinToString(" · ")) } }.getOrThrow()
    }
    fun install() = work(NineRouterPhase.INSTALLING) {
        check(process?.isAlive != true)
        val stage = stagePayload(VERSION)
        try { activatePayload(stage, VERSION) } finally { stage.deleteRecursively() }
    }

    private val stageDir get() = File(root, ".update")

    /** A staged download is reusable only for the exact version it fetched. */
    private fun stagedReady(version: String): Boolean =
        File(stageDir, "node_modules/9router/app/custom-server.js").isFile &&
            runCatching { File(stageDir, ".harness-version").readText().trim() }.getOrNull() == version

    /**
     * Downloads [version] beside the live install. The running server keeps
     * serving from the old modules and the data directory (providers,
     * accounts, API key) is never touched, so staging is safe mid-run; only
     * [activatePayload] needs the router idle.
     */
    private suspend fun stagePayload(version: String): File {
        NineRouterRelease.validate(version)
        check(linux.isReady) { "Install the Linux toolchain first." }
        if (stagedReady(version)) return stageDir
        linux.install(listOf("nodejs", "npm"), "9Router").getOrThrow()
        root.mkdirs()
        val stage = stageDir
        check(!stage.exists() || stage.deleteRecursively()) { "Could not clear the previous install attempt." }
        stage.mkdirs()
        val quote = { text: String -> "'" + text.replace("'", "'\\''") + "'" }
        val installer = linux.shellProcessBuilder("npm install --prefix ${quote(stage.absolutePath)} --ignore-scripts --omit=optional --no-audit --no-fund 9router@${version} sql.js@1.14.1")
            .directory(stage).redirectErrorStream(true).apply { environment()["npm_config_cache"] = File(root, "cache/npm").absolutePath }.start()
        val tail = StringBuilder()
        val reader = scope.launch { drain(installer, tail) }
        try {
            check(installer.waitFor(15, TimeUnit.MINUTES)) { "Installation timed out. Check your connection and retry." }
            reader.join()
            check(installer.exitValue() == 0 && File(stage, "node_modules/9router/app/custom-server.js").isFile) { "9Router installation failed.\n${synchronized(tail) { tail.toString() }}" }
            File(stage, ".harness-version").writeText(version)
        } catch (e: Exception) {
            stage.deleteRecursively()
            throw e
        } finally { if (installer.isAlive) installer.destroyForcibly() }
        return stage
    }

    /** Swaps a staged download in, restoring the previous modules on failure. Caller stops the server first. */
    private fun activatePayload(stage: File, version: String) {
        check(stagedReady(version)) { "The staged 9Router download is incomplete. Retry the update." }
        val backup = File(root, ".previous_modules")
        val modules = File(root, "node_modules")
        check(!backup.exists() || backup.deleteRecursively()) { "Could not prepare the update." }
        val hadModules = modules.exists()
        if (hadModules) check(modules.renameTo(backup)) { "Could not prepare the installed files for update." }
        try {
            check(File(stage, "node_modules").renameTo(modules)) { "Could not activate the new 9Router version." }
            File(stage, "package.json").copyTo(File(root, "package.json"), overwrite = true)
            File(stage, "package-lock.json").copyTo(File(root, "package-lock.json"), overwrite = true)
            val atomic = android.util.AtomicFile(marker)
            val stream = atomic.startWrite()
            try { stream.write(version.toByteArray()); atomic.finishWrite(stream) }
            catch (e: Exception) { atomic.failWrite(stream); throw e }
        } catch (e: Exception) {
            modules.deleteRecursively()
            if (hadModules) check(backup.renameTo(modules)) { "Update failed and the previous installation could not be restored." }
            throw e
        }
        backup.deleteRecursively()
    }
    fun start() = work(NineRouterPhase.STARTING) { if (process?.isAlive != true) startServer() }
    private suspend fun startServer() {
        check(server.isFile && marker.isFile && linux.isReady) { "Install 9Router first." }
        check(!portOpen()) { "Port $PORT is already in use. Stop the other service before starting 9Router." }
        linux.ensureScratchDirs(); linux.ensureShims()
        val node = File(linux.prefix, "bin/node")
        val linker = if (Build.SUPPORTED_ABIS.first().contains("64")) "/system/bin/linker64" else "/system/bin/linker"
        val args = if (Build.VERSION.SDK_INT >= 29) listOf(linker, node.absolutePath) else listOf(node.absolutePath)
        val runtime = File(root, "node-runtime.cjs").apply {
            writeText(NineRouterNodeRuntime.preload(useLinker = Build.VERSION.SDK_INT >= 29))
        }
        val lifecycle = File(root, "lifecycle.cjs").apply { writeText("const parent=process.ppid;setInterval(()=>{if(process.ppid!==parent)process.exit(0)},1500).unref();") }
        val child = ProcessBuilder(args + listOf("--require", runtime.absolutePath, "--require", lifecycle.absolutePath, "--dns-result-order=ipv4first", "--max-old-space-size=1024", server.absolutePath))
            .directory(server.parentFile!!).redirectErrorStream(true).apply {
                environment().putAll(linux.processEnv())
                environment().putAll(mapOf("PORT" to "$PORT", "HOSTNAME" to "127.0.0.1", "NODE_ENV" to "production", "NEXT_TELEMETRY_DISABLED" to "1", "NODE_PATH" to File(root, "node_modules").absolutePath, "DATA_DIR" to File(root, "data").absolutePath))
            }.start()
        process = child
        val tail = StringBuilder()
        val reader = scope.launch { drain(child, tail) }
        outputReader = reader
        try {
            withTimeout(90_000) {
                while (!portOpen()) {
                    check(child.isAlive) { "9Router exited during startup.\n${synchronized(tail) { tail.toString() }}" }; delay(300)
                }
            }
            check(child.isAlive) { "9Router stopped during startup." }
            acquire()
            scope.launch {
                try {
                    child.waitFor(); reader.join()
                    synchronized(this@NineRouterManager) {
                        if (process === child && !stopping) {
                            process = null
                            mutable.update { it.copy(phase = if (working) it.phase else idlePhase(), error = "9Router stopped unexpectedly.\n${SecretRedactor.redact(synchronized(tail) { tail.toString() })}") }
                        }
                    }
                } finally { release() }
            }
        } catch (e: Exception) { child.destroyForcibly(); process = null; throw e }
    }
    private suspend fun stopServer() {
        val child = process ?: return
        stopping = true
        try { child.destroy(); if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly(); child.waitFor(); outputReader?.join(); outputReader = null; process = null }
        finally { stopping = false }
    }
    fun stop() = work(NineRouterPhase.STOPPING) { stopServer() }
    fun restart() = work(NineRouterPhase.STARTING) { stopServer(); startServer() }
    fun setAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean("autoStart", enabled).apply()
        mutable.update { it.copy(autoStart = enabled) }
    }
    fun setAutoUpdate(enabled: Boolean) {
        prefs.edit().putBoolean("autoUpdate", enabled).remove("lastUpdateCheck").apply()
        mutable.update { it.copy(autoUpdate = enabled) }
        if (enabled) checkUpdates(automatic = true)
    }
    fun onAppOpen() {
        // Server autostart stays immediate so a first run through the
        // router is not broken; only the update check is deferred
        // past the cold-start burst (4.1-168).
        if (state.value.autoStart && installedVersion() != null) start()
        scope.launch {
            kotlinx.coroutines.delay(
                com.androidharness.app.StartupDeferral.NINE_ROUTER_CHECK_DELAY_MS,
            )
            checkUpdates(automatic = true)
        }
    }

    /** Foreground trigger, throttled inside [checkUpdates] like plugin auto-update. */
    fun onForeground() = checkUpdates(automatic = true)

    /** Epoch ms of the last update check (automatic or manual); 0 when never. */
    fun lastUpdateCheckMs(): Long = prefs.getLong("lastUpdateCheck", 0)

    fun checkUpdates(automatic: Boolean = false) = synchronized(this) {
        if (mutable.value.checkingUpdate || mutable.value.phase == NineRouterPhase.UNINSTALLING || installedVersion() == null) return@synchronized
        val now = System.currentTimeMillis()
        if (automatic && !NineRouterAutoUpdatePolicy.checkDue(now, prefs.getLong("lastUpdateCheck", 0), mutable.value.pendingUpdate != null)) return@synchronized
        prefs.edit().putLong("lastUpdateCheck", now).apply()
        mutable.update { it.copy(checkingUpdate = true, error = if (automatic) it.error else null) }
        scope.launch {
            try {
                val latest = NineRouterRelease.latest()
                val installed = installedVersion()
                if (installed != null && mutable.value.phase != NineRouterPhase.UNINSTALLING) {
                    prefs.edit().putString("latestVersion", latest).apply()
                    mutable.update { it.copy(latestVersion = latest,
                        notice = if (!automatic && !NineRouterRelease.newer(latest, installed)) "9Router is up to date." else it.notice) }
                    if (automatic) maybeAutoUpdate(latest)
                }
            } catch (e: Exception) {
                if (!automatic && installedVersion() != null) mutable.update { it.copy(error = e.message ?: "Could not check for updates.") }
            } finally { mutable.update { it.copy(checkingUpdate = false) } }
        }
    }

    /**
     * Automatic update entry: stage beside the running server, then swap
     * only once no run is sending through the router. While a run is using
     * it the update stays pending (persisted, so the next start or
     * foreground retries) and a timer re-checks until the router is idle.
     * Failures surface in state with the reason and back off instead of
     * retrying on every foreground.
     */
    private suspend fun maybeAutoUpdate(latest: String) {
        val decision = NineRouterAutoUpdatePolicy.decide(
            installedVersion(), latest, state.value.autoUpdate, routerInUse(),
            System.currentTimeMillis(), prefs.getLong("lastAutoUpdateFailure", 0),
        )
        when (decision) {
            NineRouterAutoUpdatePolicy.Decision.UP_TO_DATE -> clearPending()
            NineRouterAutoUpdatePolicy.Decision.DISABLED,
            NineRouterAutoUpdatePolicy.Decision.BACKOFF -> Unit
            NineRouterAutoUpdatePolicy.Decision.DEFER_IN_USE -> deferUpdate(latest)
            NineRouterAutoUpdatePolicy.Decision.UPDATE_NOW -> {
                if (synchronized(this) { working }) { deferUpdate(latest); return }
                update(automatic = true, knownLatest = latest)
            }
        }
    }

    private fun deferUpdate(latest: String) {
        prefs.edit().putString("pendingUpdate", latest).apply()
        mutable.update { it.copy(pendingUpdate = latest,
            notice = "9Router $latest will update automatically when no run is using it.") }
        scheduleIdleRetry()
    }

    private fun clearPending() {
        prefs.edit().remove("pendingUpdate").apply()
        mutable.update { it.copy(pendingUpdate = null) }
        synchronized(this) { idleRetry?.cancel(); idleRetry = null }
    }

    private fun scheduleIdleRetry() = synchronized(this) {
        if (idleRetry?.isActive == true) return@synchronized
        idleRetry = scope.launch {
            while (true) {
                delay(NineRouterAutoUpdatePolicy.IDLE_RETRY_MS)
                if (state.value.pendingUpdate == null) break
                if (!state.value.autoUpdate || installedVersion() == null) break
                if (synchronized(this@NineRouterManager) { working }) continue
                if (routerInUse()) continue
                // Re-resolve latest so a newer release supersedes the staged one.
                runCatching { NineRouterRelease.latest() }.getOrNull()?.let { latest ->
                    prefs.edit().putString("latestVersion", latest).apply()
                    mutable.update { it.copy(latestVersion = latest) }
                    maybeAutoUpdate(latest)
                }
                if (state.value.pendingUpdate == null) break
            }
        }
    }

    fun update() = update(automatic = false, knownLatest = null)

    private fun update(automatic: Boolean, knownLatest: String?) = work(NineRouterPhase.UPDATING) {
        val tracker = com.androidharness.app.plugins.PluginUpdateTracker(
            plugin = "9Router",
            installedVersion = installedVersion() ?: "unknown",
            sourceKind = "npm",
            sourceHost = "registry.npmjs.org",
            timeoutMs = 15 * 60 * 1000L,
        )
        try {
            tracker.phase("resolving latest version", sourceHost = "registry.npmjs.org")
            mutable.update { it.copy(detail = tracker.snapshot().summary(), updateDiagnostics = null) }
            val latest = knownLatest ?: NineRouterRelease.latest()
            prefs.edit().putString("latestVersion", latest).apply()
            mutable.update { it.copy(latestVersion = latest) }
            check(NineRouterRelease.newer(latest, installedVersion() ?: VERSION)) { "9Router is already up to date." }
            // Download beside the live server first: the router keeps
            // serving during the slow part, and a failed download changes
            // nothing. Only the swap needs the router idle and stopped.
            tracker.phase("downloading and verifying staged package with npm", sourceHost = "registry.npmjs.org")
            mutable.update { it.copy(detail = tracker.snapshot().summary()) }
            val stage = stagePayload(latest)
            tracker.phase("staged package verified", sourceHost = "registry.npmjs.org")
            if (automatic && routerInUse()) {
                deferUpdate(latest)
                return@work
            }
            tracker.phase("installing staged update")
            mutable.update { it.copy(detail = tracker.snapshot().summary()) }
            val wasRunning = process?.isAlive == true
            stopServer()
            try { activatePayload(stage, latest) }
            catch (e: Exception) {
                if ((wasRunning || state.value.autoStart) && server.isFile) runCatching { startServer() }
                throw e
            } finally { stage.deleteRecursively() }
            clearPending()
            prefs.edit().remove("lastAutoUpdateFailure").apply()
            mutable.update { it.copy(latestVersion = latest,
                notice = if (automatic) "9Router updated to $latest automatically." else "9Router updated to $latest.") }
            if (wasRunning || state.value.autoStart) {
                tracker.phase("restarting updated component")
                startServer()
                refreshProviderCatalog()
            }
            tracker.phase("update complete")
            mutable.update { it.copy(updateDiagnostics = null) }
        } catch (e: Exception) {
            val message = SecretRedactor.redact(e.message ?: "unknown error")
            val timedOut = message.contains("timed out", ignoreCase = true)
            val diagnostic = tracker.fail(e, message, timedOut)
            val summary = diagnostic.summary()
            if (automatic) {
                prefs.edit().putLong("lastAutoUpdateFailure", System.currentTimeMillis()).apply()
            }
            mutable.update { it.copy(
                error = (if (automatic) "Automatic 9Router update failed: " else "9Router update failed: ") + summary,
                updateDiagnostics = diagnostic.copyText(),
            ) }
            throw e
        }
    }

    /**
     * After an update the model list may have changed. Refresh the saved
     * catalog with the existing integration key; the provider config, its
     * selected model, and the key itself are left exactly as they were.
     * Best effort: a catalog miss never fails the update.
     */
    private suspend fun refreshProviderCatalog() {
        if (process?.isAlive != true) return
        runCatching {
            val existing = providers.providers.first().firstOrNull(::isRouterProvider) ?: return
            val key = NineRouterControl(File(root, "data")).integrationKey()
            val result = ModelCatalog.listModels(ProviderConfig("", "9Router", ProviderType.OPENAI_COMPAT, API, ""), key)
            if (result is ModelCatalog.Result.Models) providers.saveCatalog(existing.id, result.models)
        }
    }
    fun addProvider() = work(NineRouterPhase.CONNECTING) {
        if (process?.isAlive != true) startServer()
        val key = NineRouterControl(File(root, "data")).integrationKey()
        val config = ProviderConfig("", "9Router", ProviderType.OPENAI_COMPAT, API, "")
        val result = ModelCatalog.listModels(config, key)
        check(result is ModelCatalog.Result.Models) { (result as? ModelCatalog.Result.Failed)?.message ?: "Could not load 9Router models." }
        result as ModelCatalog.Result.Models
        val existing = providers.providers.first().firstOrNull(::isRouterProvider)
        val selected = existing?.model?.takeIf { id -> result.models.any { it.id == id } } ?: result.models.firstOrNull()?.id.orEmpty()
        val saved = if (existing == null) providers.add("9Router", ProviderType.OPENAI_COMPAT, API, selected, key)
            else { val next = existing.copy(type = ProviderType.OPENAI_COMPAT, baseUrl = API, model = selected); providers.update(next, key); next }
        providers.setEnabled(saved.id, true)
        providers.saveCatalog(saved.id, result.models)
        prefs.edit().putString("providerId", saved.id).apply()
        mutable.update { it.copy(providerAdded = true, notice = if (result.models.isEmpty()) "9Router added. Connect a model provider in its browser dashboard, then refresh this connection."
            else "9Router added to providers. Its models are available in Chat and Code.") }
    }
    fun removeProvider() = work(NineRouterPhase.REMOVING_PROVIDER) { removeProviders() }
    private suspend fun removeProviders() {
        val owned = providers.providers.first().filter(::isRouterProvider)
        val current = settings.settings.first().activeProviderId
        owned.forEach { providers.delete(it.id); settings.setProviderEnabled(it.id, true) }
        if (owned.any { it.id == current }) settings.setActiveSelection(com.androidharness.app.llm.HarnessProvider.ID, null)
        prefs.edit().remove("providerId").apply()
        mutable.update { it.copy(providerAdded = false) }
    }
    fun uninstall() = work(NineRouterPhase.UNINSTALLING) {
        stopServer()
        setAutoStart(false)
        removeProviders()
        linux.managedTools().values.filter { "9Router" in it.requirements }.forEach { record -> linux.releasePackageRequirement(record.name, "9Router") }
        check(!root.exists() || root.deleteRecursively()) { "Some 9Router files could not be removed. Retry uninstall." }
        prefs.edit().clear().apply()
        logState.value = ""
        synchronized(this@NineRouterManager) { idleRetry?.cancel(); idleRetry = null }
        mutable.update { it.copy(latestVersion = null, autoStart = false, providerAdded = false, pendingUpdate = null, notice = "9Router was fully uninstalled.") }
    }
    private fun drain(child: Process, tail: StringBuilder) {
        try { child.inputStream.bufferedReader().useLines { lines -> lines.forEach { line ->
            synchronized(tail) { tail.appendLine(line); if (tail.length > 6000) tail.delete(0, tail.length - 6000) }
            logState.update { (it + SecretRedactor.redact(line) + "\n").takeLast(24_000) }
        } } } catch (_: java.io.IOException) { }
    }
    private fun portOpen() = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 500) }; true }.getOrDefault(false)
    companion object {
        const val VERSION = "0.5.112"
        const val PORT = 20128
        const val DASHBOARD = "http://127.0.0.1:20128/dashboard"
        const val API = "http://127.0.0.1:20128/v1"
        internal fun isRouterProvider(config: ProviderConfig): Boolean {
            val url = config.baseUrl.toHttpUrlOrNull() ?: return false
            return url.scheme == "http" && url.host in setOf("127.0.0.1", "localhost", "::1") && url.port == PORT && url.encodedPath.trimEnd('/') == "/v1"
        }
    }
}
