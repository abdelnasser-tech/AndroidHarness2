package com.androidharness.app

import android.app.Application
import android.content.Context
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.room.Room
import com.androidharness.app.agent.AgentEngine
import com.androidharness.app.agent.TodoStore
import com.androidharness.app.data.ChatBackupManager
import com.androidharness.app.data.DailyBackupManager
import com.androidharness.app.data.FullBackup
import com.androidharness.app.data.CheckpointStore
import com.androidharness.app.data.ImageStore
import com.androidharness.app.data.KeyStoreManager
import com.androidharness.app.data.ProviderRepository
import com.androidharness.app.data.SessionRepository
import com.androidharness.app.data.SettingsRepository
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.effectiveApiKey
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.workspace.WorkspaceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// Fire-and-forget IO scopes all come from BackgroundWork: supervised,
// logged, and recorded so env_status can surface failures instead of
// them existing only in logcat.

class HarnessApp : Application() {
    private val memoryScope = BackgroundWork.ioScope("app")
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        com.androidharness.app.local.GpuDeliveryFactory.attach(this)
    }
    lateinit var container: AppContainer
        private set

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate() {
        super.onCreate()
        // Paused LazyColumn prefetch crashes when chat items change
        // (LayoutNode.onChildRemoved). The original crash (b/469669851)
        // was fixed in Compose 1.10.1 / BOM 2026.01.01, but BOM
        // 2026.08.00 (Compose 1.12, current) has a fresh pausable-prefetch
        // crash report (b/578128208) with this flag as the workaround, and
        // 1.13 removes the flag entirely. Recheck when bumping past
        // BOM 2026.08.00: remove only with a device scroll test of a long
        // chat, or when the flag disappears upstream.
        ComposeFoundationFlags.isPausableCompositionInPrefetchEnabled = false
        // WebView.enableSlowWholeDocumentDraw() is deliberately NOT called
        // here: only the browser screenshot path needs whole-document
        // draw, and BrowserController enables it before creating its
        // WebView. Artifact/preview WebViews never pay for it.
        // Before any workspace is resolved, so no tool ever sees a filtered shared-storage tree.
        com.androidharness.app.data.env.StorageGate.install(packageName,
            granted = { com.androidharness.app.data.env.StorageAccess.isGranted(this) })
        com.androidharness.app.agent.CachePrefixLogger.init(this)
        container = AppContainer(this)
        com.androidharness.app.data.env.StorageGate.installPrivilegedRoute { cwd ->
            container.deviceAccess.liveTier(cwd).let {
                it == com.androidharness.app.data.env.ExecutionTier.ROOT || it == com.androidharness.app.data.env.ExecutionTier.PRIVILEGED
            }
        }
        memoryScope.launch { container.settings.ensureRumbleCombo() }
        // A force stop clears every alarm without telling the app, so set them again on each start.
        memoryScope.launch { runCatching { container.reminders.rescheduleAll() } }
        // WorkManager survives reboot; re-anchor after force-stop or time changes.
        memoryScope.launch { runCatching { container.dailyBackup.reschedule() } }
        com.androidharness.app.plugins.PluginAutoUpdateScheduler.schedule(this)
        // Foreground/resume trigger, in addition to the app-start pass and
        // the hourly worker: a long-lived process that is only resumed
        // would otherwise wait for the worker. Throttled in the container.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) { container.onForeground() }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        // Provider model auto-refresh: schedule the periodic pass from the
        // saved toggle/interval, and refresh stale catalogs shortly after
        // start, away from the first screen's work. Silent either way.
        memoryScope.launch {
            runCatching {
                val saved = container.settings.settings.first()
                com.androidharness.app.data.ModelAutoRefreshScheduler.schedule(
                    this@HarnessApp, saved.modelAutoRefreshEnabled, saved.modelAutoRefreshIntervalHours,
                )
            }
            kotlinx.coroutines.delay(20_000)
            runCatching { container.providers.refreshAllStaleCatalogs() }
        }
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.androidharness.app.agent.ImageHeapPressure.signal()
            // Synchronous, cheap cache drops first: a long chat reopening
            // under pressure must not OOM before an IO coroutine runs.
            container.sessions.clearMessageCache()
            com.androidharness.app.ui.chat.RemoteContentLoader.clearMemoryCache()
            com.androidharness.app.ui.chat.components.ToolImageMemory.clear()
            memoryScope.launch { container.localModels.releaseCachedModel() }
        }
    }
    override fun onLowMemory() {
        super.onLowMemory()
        com.androidharness.app.agent.ImageHeapPressure.signal()
        if (::container.isInitialized) {
            container.sessions.clearMessageCache()
            com.androidharness.app.ui.chat.RemoteContentLoader.clearMemoryCache()
            com.androidharness.app.ui.chat.components.ToolImageMemory.clear()
            memoryScope.launch { container.localModels.releaseCachedModel() }
        }
    }
}

class AppContainer(val appContext: Context) {
    /** Shared scope for unmanaged IO work, supervised by [BackgroundWork]. */
    private val ioScope = BackgroundWork.ioScope("container")

    /** Deep-link channel: run-result notifications deliver a session id here. */
    val pendingSessionId = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    val pendingSubagentChat = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)
    /** Successful repository imports open their own files, independent of the old chat's workspace. */
    val pendingImportedWorkspace = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Share-target channel: content awaiting a regular Chat destination and draft import. */
    val pendingShare = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.data.PendingShare?>(null)

    /** Selected-code prompt waiting for its specific chat composer. */
    val pendingCodeDraft = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.ui.files.CodeChatDraft?>(null)

    /** Build/test failure prompt waiting for a fresh chat to run it. */
    val pendingAgentPrompt = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** In-app nav channel: a screen asking Settings to scroll to a section. */
    val pendingSettingsScroll = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    val keys = KeyStoreManager(appContext)
    init {
        com.androidharness.app.llm.ProviderNetwork.settings = keys::providerProxy
        // Stable per-install Meta safety_identifier, installed before any
        // provider can run. A keystore failure must not crash startup; the
        // policy fallback covers that process and the next launch retries.
        runCatching {
            com.androidharness.app.llm.PromptCachePolicy.installSafetySecret(keys.safetyInstallSecret())
        }
    }
    val settings = SettingsRepository(appContext)

    /** Durable request log; opened lazily so a user who never enables it pays nothing. */
    val debugLog: com.androidharness.app.llm.debug.DebugLogRepository by lazy {
        com.androidharness.app.llm.debug.DebugLogRepository(
            com.androidharness.app.llm.debug.DebugLogDatabase.open(appContext).dao(),
        ) { id -> db.dao().session(id)?.title }
    }

    @Volatile private var debugPersist = false

    init {
        // Provider debug console: persisted switches. History lives in its own database,
        // so nothing has to be restored into memory at startup.
        val debugCapture = com.androidharness.app.llm.debug.DebugCapture
        // The file-based archive is gone; drop its leftover so no old log lingers.
        runCatching { java.io.File(appContext.filesDir, "provider-debug-traces.enc").delete() }
        ioScope.launch {
            settings.settings.collect { value ->
                debugCapture.enabled = value.debugConsoleEnabled
                debugCapture.captureBodies = value.debugConsoleBodies
                debugPersist = value.debugConsolePersist && value.debugConsoleEnabled
            }
        }
        ioScope.launch {
            // A live stream republishes every half second; debounce the write so a
            // running answer does not hit SQLite on every event.
            var pending: kotlinx.coroutines.Job? = null
            debugCapture.store.traces.collect { traces ->
                if (!debugPersist) return@collect
                pending?.cancel()
                pending = launch {
                    kotlinx.coroutines.delay(800)
                    runCatching {
                        debugLog.save(traces)
                        debugLog.prune()
                    }.onFailure {
                        if (it is CancellationException) throw it
                        android.util.Log.e("HarnessApp", "debug log persist failed", it)
                    }
                }
            }
        }
    }
    private val configurationRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val pluginManager = com.androidharness.app.plugins.PluginManager(appContext, configurationRevision,
        com.androidharness.app.plugins.PluginDownloads(githubToken = { github.accessToken() })) { pluginRuntime }
    private val pluginRuntime by lazy {
        object : com.androidharness.app.plugins.PluginRuntime {
            override val ready get() = linuxEnv.isReady
            override suspend fun available(wanted: List<String>): List<String> {
                val index = linuxEnv.getPackageIndex()
                // A fresh environment needs its core shell before any runtime can start.
                val core = if (linuxEnv.bashExecutable() == null) linuxEnv.corePackages else emptyList()
                return (core + wanted).distinct().filter { it in index }
            }
            override suspend fun install(packages: List<String>, requester: String,
                progress: suspend (com.androidharness.app.data.env.PackageInstallStatus) -> Unit) {
                if (packages.isNotEmpty()) linuxEnv.install(packages, requester, progress).getOrThrow()
            }
            override fun process(command: String) = linuxEnv.shellProcessBuilder(command)
        }
    }
    val configuration = com.androidharness.app.config.HarnessConfigRepository(appContext, keys, pluginManager, configurationRevision)
    val pluginHooks = com.androidharness.app.config.PluginHooks(appContext) { linuxEnv.shellProcessBuilder(it) }
    private val lastForegroundPluginCheck = java.util.concurrent.atomic.AtomicLong(0)
    private val managedUpdatesInFlight = AtomicBoolean(false)

    /** Resume trigger for automatic updates, throttled so activity churn cannot hammer sources. */
    fun onForeground() {
        // 9Router throttles itself and defers while a run is using it.
        runCatching { nineRouter.onForeground() }
        runCatching { cacheKeepalive.recoverOnForeground() }
        runCatching { dailyBackup.migrateOnForeground() }
        managedComponentUpdates()
        val now = System.currentTimeMillis()
        val policy = com.androidharness.app.plugins.PluginAutoUpdatePolicy
        // Read once: the due check and the CAS must agree on the same
        // previous value, or a racing foreground call can slip through.
        val lastCheck = lastForegroundPluginCheck.get()
        if (!policy.foregroundDue(lastCheck, now)) return
        if (!lastForegroundPluginCheck.compareAndSet(lastCheck, now)) return
        ioScope.launch {
            runCatching { pluginManager.autoUpdate(every = policy.FOREGROUND_INTERVAL_MS) }.getOrNull()
                ?.failures?.takeIf { it.isNotEmpty() }
                ?.let { com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it) }
        }
    }

    /**
     * Automatic upkeep for AH2-managed components besides plugins and
     * 9Router, each throttled to six hours (see ManagedComponentAutoUpdate),
     * checked on start, on foreground, and from the hourly periodic worker:
     * - CodeGraph auto-updates when a newer release exists, if the user
     *   left its auto-update toggle on (the default). It is a ~170 MB
     *   download and a new version can change tool schemas and the index
     *   format, so the safeguards are: only an existing install updates
     *   (never a first install), never while a run or subagent is active,
     *   and a failed attempt waits out the throttle instead of retrying
     *   on every foreground. The old bundle is kept until the new version
     *   verifies, with rollback on failure, and workspace indexes are
     *   never touched. With the toggle off it only auto-checks, so the
     *   settings badge stays current without opening the page.
     * - JADX MCP auto-updates the same way to the newest upstream release
     *   of 1013503897/jadx-headless-mcp, verified against the asset digest
     *   GitHub publishes when there is one, then start-probed with
     *   rollback to the old jar on failure; the pin is the known-good
     *   floor. With its toggle off it only
     *   converges to the version this build pins (SHA-256 verified) when
     *   an older install is present, so an app update that bumps the pin
     *   does not wait for a manual reinstall.
     * - The GPU runtime converges to the exact hash this build bundles:
     *   its library file is named by hash, so an app update that bumps the
     *   runtime orphans the previous library and reports NOT_INSTALLED.
     *   When that orphaned library is still on disk (proof the user
     *   installed it; a deleted runtime stays deleted), the bundled
     *   replacement downloads automatically under the same throttle and
     *   no-run gate. A user-cancelled download is respected. On Play
     *   builds the module updates with the app and no orphan file exists,
     *   so this never fires there.
     * Deliberately manual, no automatic path: the Linux toolchain (package
     * upgrades change the shell under every MCP server), local models
     * (multi-GB user-chosen files), Android SDK platforms (user-chosen API
     * level), and user-configured MCP servers (their command is the user's
     * config and workspace trust hashes it; npx-style servers resolve
     * latest at launch by their own design).
     */
    internal fun managedComponentUpdates() {
        // Foreground churn can call this repeatedly; one pass at a time.
        if (!managedUpdatesInFlight.compareAndSet(false, true)) return
        ioScope.launch {
            try {
                val prefs = appContext.getSharedPreferences("managed_updates", android.content.Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val policy = com.androidharness.app.data.env.ManagedComponentAutoUpdate
                val currentSettings = runCatching { settings.settings.first() }.getOrNull()
                fun runsActive() = runManager.runningSessionIds.value.isNotEmpty() ||
                    runManager.subagents.runs.value.any { it.status.active }
                // Large auto-downloads defer on metered networks (see
                // ManagedComponentAutoUpdate). Unknown network state
                // counts as metered: deferring is recoverable, spending
                // a capped plan is not.
                val metered = runCatching {
                    val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
                    val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                    caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
                }.getOrDefault(true)

                // CodeGraph: check on the throttle either way (badge), then
                // install automatically when allowed and an update exists.
                val codeGraphState = codeGraph.state.value
                if (codeGraphState.version != null && !codeGraphState.busy &&
                    now - prefs.getLong("codeGraphCheck", 0) >= policy.INTERVAL_MS) {
                    // Timestamp before the attempt: failures wait out the
                    // throttle instead of looping on every foreground.
                    prefs.edit().putLong("codeGraphCheck", now).apply()
                    val checked = runCatching { codeGraph.checkForUpdates() }
                        .onFailure { BackgroundWork.record("codegraph", it) }.getOrNull()
                    if (checked != null && checked.updateAvailable &&
                        currentSettings?.codeGraphAutoUpdate == true && metered) {
                        // Do not consume the throttle on a deferral: the
                        // next foreground on an unmetered network retries.
                        prefs.edit().putLong("codeGraphCheck", 0).apply()
                        BackgroundWork.record("codegraph",
                            "update to ${checked.latest ?: "latest"} deferred: metered network, ~170 MB download waits for unmetered")
                    } else if (checked != null && checked.updateAvailable &&
                        policy.allowed(
                            installed = true,
                            autoUpdateEnabled = currentSettings?.codeGraphAutoUpdate == true,
                            busy = codeGraph.state.value.busy,
                            runsActive = runsActive(),
                            meteredNetwork = metered,
                        )) {
                        val result = runCatching { codeGraph.installOrUpdate() }
                            .onFailure { BackgroundWork.record("codegraph", it) }.getOrNull()
                        if (result?.failed == true) {
                            BackgroundWork.record("codegraph", result.message ?: "install failed")
                        } else if (result != null) {
                            BackgroundWork.clear("codegraph")
                        }
                    }
                }

                // JADX: auto-update to latest, or converge to the pin when
                // the toggle is off and the install predates it.
                val jadxVersion = runCatching { jadx.refresh().version }.getOrNull()
                if (jadxVersion != null && !jadx.state.value.busy) {
                    val autoUpdate = currentSettings?.jadxAutoUpdate == true
                    val predatesPin = com.androidharness.app.data.env.JadxProvision
                        .isNewer(com.androidharness.app.data.env.JadxProvision.VERSION, jadxVersion)
                    if (autoUpdate && policy.due(
                            installed = true, autoUpdateEnabled = true,
                            busy = false, runsActive = runsActive(),
                            lastAttemptMs = prefs.getLong("jadxAutoUpdate", 0),
                            nowMs = now,
                            meteredNetwork = metered,
                        )) {
                        prefs.edit().putLong("jadxAutoUpdate", now).apply()
                        runCatching { jadx.autoUpdateIfAvailable() }
                            .onFailure { BackgroundWork.record("jadx", it) }
                            .onSuccess { BackgroundWork.clear("jadx") }
                    } else if (!autoUpdate && predatesPin && !runsActive() && !metered &&
                        now - prefs.getLong("jadxConverge", 0) >= policy.INTERVAL_MS) {
                        prefs.edit().putLong("jadxConverge", now).apply()
                        runCatching { jadx.installOrUpdate(useLatestRelease = false) }
                            .onFailure { BackgroundWork.record("jadx", it) }
                            .onSuccess { BackgroundWork.clear("jadx") }
                    } else if (metered && (autoUpdate || predatesPin)) {
                        BackgroundWork.record("jadx",
                            "update deferred: metered network, download waits for unmetered")
                    }
                }

                // GPU runtime: converge to the bundled hash when a previous
                // install was orphaned by an app update (see above).
                val gpuState = localModels.gpuSupport.state.value
                val staleGpuRuntime = runCatching {
                    java.io.File(appContext.noBackupFilesDir, "gpu-runtime")
                        .listFiles().orEmpty().any { it.isFile && it.name.endsWith(".so") }
                }.getOrDefault(false)
                if (gpuState.phase in setOf(
                        com.androidharness.app.local.GpuInstallPhase.NOT_INSTALLED,
                        com.androidharness.app.local.GpuInstallPhase.FAILED,
                    ) && policy.convergeDue(
                        staleInstallPresent = staleGpuRuntime,
                        busy = gpuState.busy,
                        runsActive = runsActive(),
                        lastAttemptMs = prefs.getLong("gpuConverge", 0),
                        nowMs = now,
                        meteredNetwork = metered,
                    )) {
                    prefs.edit().putLong("gpuConverge", now).apply()
                    runCatching { localModels.gpuSupport.install() }
                        .onFailure { BackgroundWork.record("gpu", it) }
                        .onSuccess { BackgroundWork.clear("gpu") }
                }
            } finally {
                managedUpdatesInFlight.set(false)
            }
        }
    }

    init {
        // Plugins with automatic updates are checked shortly after start, away from the first screen's work.
        // The periodic worker covers long-running installs; failures notify either way.
        ioScope.launch {
            kotlinx.coroutines.delay(30_000)
            runCatching { pluginManager.autoUpdate() }.getOrNull()
                ?.failures?.takeIf { it.isNotEmpty() }
                ?.let { com.androidharness.app.plugins.PluginAutoUpdateWorker.notifyFailure(appContext, it) }
            managedComponentUpdates()
        }
    }
    internal val runtimePolicy = AppRuntimePolicy(appContext, settings)
    /** Voice providers (speech-to-text and text-to-speech) with per-provider keys. */
    val voiceProviders = com.androidharness.app.data.audio.VoiceProviderRepository(appContext, keys)
    /** Microsoft Edge voice catalogue, cached on disk for a day. */
    val edgeVoices = com.androidharness.app.data.audio.EdgeVoiceCatalog(appContext)
    /** Keeps the advertised Edge build current so read-aloud is not refused. */
    val edgeVersion = com.androidharness.app.data.audio.EdgeVersionProvider(appContext)
    /** Reads assistant replies with Android TTS or the selected voice provider. */
    val tts = com.androidharness.app.data.audio.TtsController(appContext, settings, keys, voiceProviders, edgeVoices, edgeVersion)
    internal val editorScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val editorDrafts = com.androidharness.app.ui.files.EditorDraftStore(
        java.io.File(appContext.noBackupFilesDir, "editor-drafts"), editorScope)
    internal val editorTabs = com.androidharness.app.ui.files.EditorTabsStore(
        java.io.File(appContext.noBackupFilesDir, "editor-tabs"), editorScope)
    val localModels = com.androidharness.app.local.LocalModelManager(appContext)
    val chatGpt = com.androidharness.app.chatgpt.ChatGptAccounts(keys::chatGptCredentials, keys::putChatGptCredentials,
        onConnected = { config ->
            settings.setActiveSelection(config.id, config.model)
        }, onDisconnected = { id ->
            runManager.runningSessionIds.value.filter {
                val saved = runManager.controls.flow(it).value
                saved.provider?.id == id || id in saved.usedProviderIds ||
                    runManager.subagents.runs.value.any { run -> run.sessionId == it && run.status.active && run.providerId == id }
            }
                .forEach { runManager.stopAndJoin(it) }
        })
    val providers: ProviderRepository = ProviderRepository(appContext, keys, localModels, chatGpt, settings)

    init {
        com.androidharness.app.llm.RotatingKeyProvider.pools = providers::controls
        ProviderFactory.chatGptProvider = com.androidharness.app.chatgpt.ChatGptProvider(chatGpt::accessToken,
            modelEntry = { id, model -> chatGpt.state.value.accounts.firstOrNull { it.providerId == id }?.models?.firstOrNull { it.id == model } })
        com.androidharness.app.llm.ModelCatalog.chatGptModels = { chatGpt.refreshModels(it) }
        ProviderFactory.localProvider = com.androidharness.app.local.LocalModelProvider(localModels) {
            settings.settings.first().localModelAgentContext
        }
    }
    val screenshotPolicy = com.androidharness.app.data.ScreenshotPolicy()

    private val db = Room.databaseBuilder(appContext, AppDatabase::class.java, "harness.db")
        .addMigrations(
            AppDatabase.MIGRATION_31_32, AppDatabase.MIGRATION_30_31, AppDatabase.MIGRATION_29_30, AppDatabase.MIGRATION_28_29, AppDatabase.MIGRATION_27_28, AppDatabase.MIGRATION_26_27, AppDatabase.MIGRATION_25_26, AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_23_24, AppDatabase.MIGRATION_22_23, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_19_20, AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6,
            AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8,
            AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18,
        )
        .addCallback(AppDatabase.OVERSIZED_ROW_SANITIZER)
        // Only kicks in when no migration path exists (pre-v4 databases);
        // the v4→v5 path above preserves sessions and usage totals.
        .fallbackToDestructiveMigration(true)
        .build()
    val images = ImageStore(appContext)
    /** On-device text reading for models that cannot see images. */
    val imageText = com.androidharness.app.data.ImageText(images)
    val sessions = SessionRepository(db, images)
    val memory = com.androidharness.app.data.MemoryRepository(db, settings)
    val chatModels = com.androidharness.app.data.ChatModelRepository(settings, providers, sessions)
    suspend fun startChatAgent(profile: com.androidharness.app.data.ChatAgentProfile): String {
        profile.validated()
        val id = sessions.createSession(profile.name, workspace.currentProjectOnce().id,
            com.androidharness.app.data.ConversationConfig(kind = com.androidharness.app.data.ConversationKind.CHAT, agent = profile))
        chatModels.initialize(id)
        settings.setLastActiveSessionId(id)
        return id
    }

    private suspend fun canRecallChat(from: String?, target: String): Boolean {
        val source = from?.let { sessions.session(it) } ?: return false
        val destination = sessions.session(target) ?: return false
        val config = com.androidharness.app.data.ConversationConfig.decode(source.conversationJson)
        return com.androidharness.app.data.ChatHistoryPolicy.canRead(config,
            com.androidharness.app.data.ConversationConfig.decode(destination.conversationJson), settings.settings.first())
    }
    val chatBackup by lazy { ChatBackupManager(db, appContext, workspace) }
    val fullBackup by lazy { FullBackup(this) }
    val dailyBackup by lazy { DailyBackupManager(appContext, chatBackup, containerProvider = { this }) }
    val snippets = com.androidharness.app.data.SnippetRepository(db.dao())

    val sshConnections = com.androidharness.app.workspace.SshConnections(keys)
    val workspace = WorkspaceManager(appContext, db.dao(), sshConnections)
    val fileHistory = com.androidharness.app.data.WorkspaceFileHistory(java.io.File(appContext.filesDir, "workspace-file-history"))
    val checkpoints = CheckpointStore(db.dao(), fileHistory)

    val todoStore = TodoStore(java.io.File(appContext.filesDir, "todos"))
    val repoMap = com.androidharness.app.repomap.RepoMapCache()
    private val fetchClient = OkHttpClient()
    val linuxEnv =
        com.androidharness.app.data.env.LinuxEnvironmentManager(appContext) { keys.githubToken() }
    val wirelessAdb = com.androidharness.app.data.env.adb.WirelessAdbManager(appContext)
    val shizuku = com.androidharness.app.data.env.ShizukuManager(appContext, wireless = wirelessAdb)
    val dhizuku = com.androidharness.app.data.env.DhizukuManager(appContext)
    val deviceAccess = com.androidharness.app.data.env.DeviceAccessManager(appContext, shizuku, linuxEnv,
        projectForSession = { sessions.session(it)?.projectId }, dhizuku = dhizuku)
    val shellRouter = com.androidharness.app.data.env.ShellTierRouter(appContext, shizuku, linuxEnv, deviceAccess)
    val codeGraph = com.androidharness.app.data.env.CodeGraphManager(linuxEnv, shellRouter)
    val jadx = com.androidharness.app.data.env.JadxManager(linuxEnv)
    val jadxMcpEnabled = AtomicBoolean(false)
    private val deployScope = BackgroundWork.ioScope("deploy")

    init {
        // Package-set changes must invalidate the deployed-copy cache, or the
        // privileged tier keeps serving the old toolchain until a restart.
        // The new package set is also re-staged and deployed right away, in the
        // background, so the work overlaps the model's next turn instead of
        // stalling the first privileged shell command after an install.
        linuxEnv.deployStateListener = {
            shizuku.invalidateDeployState()
            if (shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                shizuku.serviceState.value.isReady
            ) {
                deployScope.launch {
                    runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            android.util.Log.e("HarnessApp", "background shell-tier deploy failed", it)
                            BackgroundWork.record("deploy", it)
                        }
                }
            }
        }
    }

    val updates = com.androidharness.app.data.update.UpdateManager(appContext, deviceAccess)
    internal val sync by lazy { com.androidharness.app.data.transfer.SyncManager(keys, sshConnections) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before syncing files.", action)
    } }
    internal val ftpShare by lazy { com.androidharness.app.data.transfer.FtpShareManager(appContext) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before changing shared files.", action)
    } }
    val backgroundProcesses = com.androidharness.app.data.BgProcessStore(
        appContext, linuxEnv, shizuku, workspaceRoot = workspace.appPrivateRoot, deviceAccess = deviceAccess,
    )

    init { deviceAccess.stopBackgroundTasks = backgroundProcesses::stopPrivilegedTasks }

    @Volatile
    private var projectSkillsDir: java.io.File? = null
    private val disabledSkills = AtomicReference<Set<String>>(emptySet())
    private val webSearchProvider = AtomicReference("keyless")
    private val disabledSearchProviders = AtomicReference<Set<String>>(emptySet())
    private val searchKeyMigrated = AtomicBoolean(false)

    /**
     * Every search provider web_search may use, resolved per call so Settings changes
     * apply to the very next search without a restart. Tool descriptions read this
     * without rotating keys so listing the tools does not skip a key's turn.
     */
    val searchSetup: com.androidharness.app.tools.SearchSetup
        get() = buildSearchSetup(disabledSearchProviders.get(), rotate = false)

    /** The provider web_fetch borrows page extraction from: Tavily when it is on, else the first ready one. */
    val searchApiConfig: com.androidharness.app.tools.SearchApiConfig?
        get() = searchSetup.let { it.config("tavily") ?: it.apis.firstOrNull() }

    private fun buildSearchSetup(disabled: Set<String>, rotate: Boolean): com.androidharness.app.tools.SearchSetup {
        val apis = com.androidharness.app.tools.SearchProviders.apis.filter { it.id !in disabled }.mapNotNull { info ->
            searchApiConfigFor(info.id, rotate).takeIf { it.keys.isNotEmpty() || info.sharedKey != null }
        }
        return com.androidharness.app.tools.SearchSetup(apis, keyless = com.androidharness.app.tools.SearchProviders.KEYLESS !in disabled)
    }

    /**
     * Enabled keys in stable order: last-successful key first, the rest are
     * failover. Tool descriptions read it without [rotate] so they do not skip a turn.
     */
    private fun searchApiConfigFor(provider: String, rotate: Boolean = true): com.androidharness.app.tools.SearchApiConfig {
        val pool = runCatching { keys.searchKeyPool(provider) }.getOrNull()
            ?: return com.androidharness.app.tools.SearchApiConfig(provider, keys.searchApiKey(provider).orEmpty())
        val ordered = (if (rotate) com.androidharness.app.llm.RotatingKeyProvider.orderedKeys("search:$provider", pool)
            else pool.keys.filter { it.enabled }).map { it.value }
        return com.androidharness.app.tools.SearchApiConfig(provider, ordered.firstOrNull().orEmpty(), ordered.drop(1))
    }

    private suspend fun resolveSearchSetup(): com.androidharness.app.tools.SearchSetup {
        val current = settings.settings.first()
        keys.migrateLegacySearchKey(current.webSearchProvider)
        webSearchProvider.set(current.webSearchProvider)
        disabledSearchProviders.set(current.disabledSearchProviders)
        return buildSearchSetup(current.disabledSearchProviders, rotate = true)
    }

    private suspend fun resolveSearchApiConfig(): com.androidharness.app.tools.SearchApiConfig? =
        resolveSearchSetup().let { it.config("tavily") ?: it.apis.firstOrNull() }

    private val cavemanSettings = AtomicReference(com.androidharness.app.data.AppSettings())
    val skills = com.androidharness.app.skills.SkillStore(
        bundled = com.androidharness.app.skills.SkillAssets.load(appContext.assets),
        userDir = java.io.File(appContext.filesDir, "skills").apply { mkdirs() },
        projectDir = { projectSkillsDir },
        disabled = { disabledSkills.get() },
        optionalBundled = {
            if (cavemanSettings.get().cavemanInstalled) com.androidharness.app.caveman.CavemanPolicy.skills else emptyMap()
        },
    )
    val browser = com.androidharness.app.browser.BrowserController(appContext, images)
    val registry = ToolRegistry.default(
        fetchClient, todoStore, backgroundProcesses, linuxEnv, shizuku, shellRouter, skills, codeGraph,
        imageStore = images,
        browserController = browser,
        searchApi = { searchApiConfig },
        searchApiRefresh = ::resolveSearchApiConfig,
        searchSetup = { searchSetup },
        searchSetupRefresh = ::resolveSearchSetup,
        artifactLoader = sessions::artifacts,
        toolOutputLoader = sessions::toolOutput,
        fileHistory = fileHistory,
        memory = memory,
        dhizuku = dhizuku,
        deviceAccess = deviceAccess,
        // Declared below; resolved on each call, after construction.
        pullRequests = { githubRepositories },
        sessionMessages = { sessions.messages(it) },
        appSettings = settings,
        plugins = pluginManager,
        capabilityReport = { sessionId, workspace -> capabilitySnapshot(sessionId, workspace).render() },
        // Declared below; resolved on each call, after construction.
        automations = com.androidharness.app.tools.AutomationToolHost(
            target = { sid ->
                val session = sessions.session(sid)
                val project = session?.projectId?.let { db.dao().project(it) }
                if (project == null) null else {
                    val provider = runManager.controls.flow(sid).value.provider
                    com.androidharness.app.tools.AutomationTarget(project.id, project.name, provider?.id, provider?.model)
                }
            },
            manager = { automation },
        ),
    )
    /** Live capability self-model for env_status; derived, never cached. */
    internal suspend fun capabilitySnapshot(
        sessionId: String?,
        workspace: com.androidharness.app.workspace.WorkspaceFs? = null,
    ): com.androidharness.app.data.env.CapabilitySnapshot {
        val prefs = deviceAccess.preferences.value
        val device = deviceAccess.environmentForAgent(null, sessionId)
        val app = settings.settings.first()
        val statuses = mcp.statuses.value
        val pluginRecords = runCatching { pluginManager.store.list() }.getOrDefault(emptyList())
        val chatSection = sessionId?.let { sessions.session(it) }
            ?.let { com.androidharness.app.data.ConversationConfig.decode(it.conversationJson).isChat }
            ?: false
        return com.androidharness.app.data.env.CapabilitySnapshot(
            accessMode = prefs.mode.label,
            rootReady = device.rootReady,
            rootState = device.rootState,
            rootAllowed = device.rootAllowed,
            temporaryRoot = prefs.temporaryRoot,
            shizukuReady = device.shizukuReady,
            shizukuUid = device.shizukuUid,
            dhizukuState = dhizuku.state.value.status.name,
            paused = device.paused,
            phoneControlAllowed = device.phoneControlAllowed,
            linuxReady = linuxEnv.isReady,
            storageGranted = linuxEnv.storageAccessGranted,
            mcp = mcp.servers.value.map { server ->
                val status = statuses[server.name]
                com.androidharness.app.data.env.CapabilitySnapshot.McpLine(
                    server.name,
                    when {
                        !server.enabled -> "disabled"
                        status == null -> "not connected yet"
                        else -> status.state
                    },
                    status?.toolCount ?: 0,
                    status?.error,
                )
            },
            // Scope-aware: active here vs disabled here vs other projects,
            // so env_status never presents a disabled or foreign plugin
            // as usable in this workspace. The Chat section loads no
            // plugin configuration at all, so it must never read as
            // active there even though a workspace scope exists.
            plugins = com.androidharness.app.plugins.PluginIdentity.envStatusLines(
                pluginRecords,
                workspace?.let { runCatching { pluginManager.workspaceScope(it) }.getOrNull() },
                chatSection = chatSection,
            ),
            chatSection = chatSection,
            jadxVersion = jadx.state.value.version,
            jadxEnabled = jadxMcpEnabled.get(),
            jadxRunning = jadx.state.value.running,
            codeGraphVersion = codeGraph.state.value.version,
            codeGraphUpdate = codeGraph.state.value.updateAvailable,
            nineRouterPhase = nineRouter.state.value.phase.name,
            nineRouterVersion = nineRouter.state.value.installedVersion,
            nineRouterAutoUpdate = nineRouter.state.value.autoUpdate,
            gpuPhase = localModels.gpuSupport.state.value.phase.name,
            localModelsInstalled = localModels.installed.value.size,
            localModelLoaded = localModels.loaded.value,
            settingsTools = true,
            memoryEnabled = app.memoryEnabled,
            worldBookEnabled = app.worldBookEnabled,
            skillsCount = runCatching { skills.list().size }.getOrDefault(0),
            deferTools = app.deferTools,
            summaryEnabled = app.summaryEnabled,
            appUid = android.os.Process.myUid(),
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            linuxPackageCount = linuxEnv.installedPackages().size,
            linuxPrefix = linuxEnv.prefix.absolutePath,
            tmpPrefix = linuxEnv.tmpPrefix,
            tmpDeployed = shizuku.isTmpPrefixDeployed(linuxEnv.deployedTag()),
            chatRecallEnabled = sessionId?.let { sessions.session(it) }
                ?.let { com.androidharness.app.data.ConversationConfig.decode(it.conversationJson).personalizationEnabled }
                ?: true,
            selectedModel = run {
                val provider = providers.providers.first()
                    .firstOrNull { it.id == app.activeProviderId }
                val model = app.activeModel ?: provider?.model
                listOfNotNull(provider?.name, model).joinToString(" / ").ifBlank { null }
            },
            subagentsEnabled = app.subagentsEnabled,
            backgroundSubagents = app.backgroundSubagents,
            autoContinueQuestions = app.autoContinueQuestions,
            browserAvailable = true,
            backupSummary = dailyBackup.settings.value.let { b ->
                "enabled=${b.enabled}, destination=" +
                    com.androidharness.app.data.DailyBackupDestinationPolicy.label(
                        com.androidharness.app.data.DailyBackupDestinationPolicy.select(
                            android.os.Build.VERSION.SDK_INT, b.folderUri)) +
                    ", state=${b.runState}, phase=${b.runPhase ?: "none"}" +
                    ", repairNeeded=${b.repairNeeded}, retryDue=${b.retryDue}" +
                    ", lastSuccessAt=${b.lastSuccessAt}, lastFailureAt=${b.lastFailureAt}" +
                    ", lastFile=${b.lastFileName ?: "unknown"}; Backup now shows queued and running phase in Settings, Backup, Daily automatic backups"
            },
            notificationsAllowed = androidx.core.app.NotificationManagerCompat.from(appContext)
                .areNotificationsEnabled(),
            batteryExempt = runCatching {
                appContext.getSystemService(android.os.PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(appContext.packageName)
            }.getOrNull(),
            runInBackground = app.runInBackground,
            cacheKeepalive = "enabled=${app.cacheKeepaliveEnabled}, interval=${app.cacheKeepaliveIntervalMinutes}m, " +
                "maxPings=${app.cacheKeepaliveMaxPings}, Meta 24h retention=${app.metaCacheRetention24h}; " +
                "problem-cache diagnostics name pending tool-schema fold changes",
            managedComponents = runCatching { managedComponentLines(app, pluginRecords) }
                .getOrDefault(emptyList()),
            nowMs = System.currentTimeMillis(),
        )
    }

    /**
     * Plain per-component update status for env_status. Every value comes
     * from the same state Settings shows; nothing here triggers a check or
     * a download. The mode names the real policy per component (see
     * [managedComponentUpdates] for the automatic paths and why the rest
     * stay manual).
     */
    private fun managedComponentLines(
        app: com.androidharness.app.data.AppSettings,
        pluginRecords: List<com.androidharness.app.plugins.InstalledPlugin>,
    ): List<com.androidharness.app.data.env.ManagedComponentLine> {
        val auto = com.androidharness.app.data.env.ManagedComponentLine.Mode.AUTO
        val manual = com.androidharness.app.data.env.ManagedComponentLine.Mode.MANUAL
        val converge = com.androidharness.app.data.env.ManagedComponentLine.Mode.CONVERGE
        val managedPrefs = appContext.getSharedPreferences("managed_updates", android.content.Context.MODE_PRIVATE)
        val cg = codeGraph.state.value
        val jx = jadx.state.value
        val router = nineRouter.state.value
        val gpu = localModels.gpuSupport.state.value
        val autoPlugins = pluginRecords.count {
            it.autoUpdate && it.origin.kind in com.androidharness.app.plugins.PluginAutoUpdatePolicy.updatableKinds
        }
        val appUpdate = when (val step = updates.step.value) {
            is com.androidharness.app.data.update.UpdateManager.Step.Available ->
                step.release.tag to true
            is com.androidharness.app.data.update.UpdateManager.Step.Downloading ->
                step.release.tag to true
            is com.androidharness.app.data.update.UpdateManager.Step.Installing ->
                step.release.tag to true
            else -> null to false
        }
        return listOf(
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "AndroidHarness 2 app",
                installed = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                latest = appUpdate.first,
                updateAvailable = appUpdate.second,
                mode = manual,
                note = "update checks run automatically; installing is always the user's tap",
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "CodeGraph",
                installed = cg.version,
                latest = cg.latest,
                updateAvailable = cg.updateAvailable,
                mode = if (app.codeGraphAutoUpdate) auto else manual,
                lastCheckMs = managedPrefs.getLong("codeGraphCheck", 0),
                note = listOfNotNull(
                    if (app.codeGraphAutoUpdate) "auto-update toggle on, checked every 6h, never during a run or on a metered network"
                    else "auto-update toggle off; checks still run so the badge stays current",
                    BackgroundWork.failures.value["codegraph"]?.let { "last background result: $it" },
                ).joinToString("; "),
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "JADX MCP",
                installed = jx.version,
                latest = jx.latest,
                updateAvailable = jx.updateAvailable,
                mode = if (app.jadxAutoUpdate) auto else converge,
                lastCheckMs = managedPrefs.getLong("jadxAutoUpdate", 0),
                note = listOfNotNull(
                    if (app.jadxAutoUpdate) "auto-update toggle on, newest upstream release, digest-verified when published, never on a metered network"
                    else "auto-update toggle off; converges to the version this build pins",
                    BackgroundWork.failures.value["jadx"]?.let { "last background result: $it" },
                ).joinToString("; "),
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "9Router",
                installed = router.installedVersion,
                latest = router.latestVersion,
                updateAvailable = router.updateAvailable,
                mode = if (router.autoUpdate) auto else manual,
                lastCheckMs = nineRouter.lastUpdateCheckMs(),
                note = listOfNotNull(
                    if (router.autoUpdate) "auto-update on, staged beside the running server, swapped in when idle"
                        else "auto-update off in 9Router settings",
                    router.pendingUpdate?.let { "update to $it pending until idle" },
                ).joinToString("; "),
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "Plugins",
                installed = if (pluginRecords.isEmpty()) null
                    else "${pluginRecords.size} installed, $autoPlugins with auto-update on",
                mode = if (autoPlugins > 0) auto else manual,
                lastCheckMs = pluginRecords.maxOfOrNull { it.checkedAt } ?: 0,
                note = "per-plugin toggle; npm/github/git sources update themselves, others are manual",
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "Linux toolchain",
                installed = if (linuxEnv.isReady) "${linuxEnv.installedPackages().size} packages" else null,
                mode = manual,
                note = "package upgrades are user-started; they change the shell under every MCP server",
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "GPU runtime",
                installed = if (gpu.phase == com.androidharness.app.local.GpuInstallPhase.READY)
                    "ready (bundled hash)" else null,
                mode = converge,
                lastCheckMs = managedPrefs.getLong("gpuConverge", 0),
                note = listOfNotNull(
                    "phase ${gpu.phase.name}; exact hash bundled with the app, an existing install " +
                        "re-downloads automatically after an app update (never on a metered network), first install is the user's tap",
                    BackgroundWork.failures.value["gpu"]?.let { "last background result: $it" },
                ).joinToString("; "),
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "Local models",
                installed = localModels.installed.value.size.takeIf { it > 0 }
                    ?.let { "$it installed" },
                mode = manual,
                note = "multi-GB user-chosen files; never replaced automatically",
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "MCP servers",
                installed = mcp.servers.value.size.takeIf { it > 0 }
                    ?.let { "$it configured" },
                mode = manual,
                note = "user-configured commands, workspace trust hashes them; npx-style servers " +
                    "resolve latest at launch by their own design",
            ),
        )
    }

    val mcp = com.androidharness.app.tools.mcp.McpManager(appContext, linuxEnv, keys, codeGraph, configuration, jadx, jadxEnabled = { jadxMcpEnabled.get() })
    val github = com.androidharness.app.github.GitHubAuth(BuildConfig.GITHUB_CLIENT_ID,
        keys::githubCredential, keys::putGitHubCredential, { refreshGitHubAuth() })
    fun routedProvider(): com.androidharness.app.llm.LlmProvider =
        com.androidharness.app.llm.FallbackProvider(
                factory = ProviderFactory::create,
                resolve = { target ->
                    // A configured fallback target is explicit user consent.
                    // Do not silently disqualify it when the live catalog is
                    // stale, unloaded, filtered, or temporarily missing it.
                    providers.providers.first().firstOrNull { it.id == target.providerId && it.enabled }
                        ?.copy(model = target.model)
                },
                keyFor = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID) providers.harnessApiKey()
                    else {
                        val live = providers.providers.first().firstOrNull { it.id == config.id }
                        if (live == null || live.baseUrl.trimEnd('/') != config.baseUrl.trimEnd('/') || live.type != config.type) ""
                        else config.effectiveApiKey(providers.apiKey(config.id))
                    }
                },
                destination = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID)
                        com.androidharness.app.llm.HarnessProvider.pool[config.model]?.baseUrl ?: config.baseUrl
                    else config.baseUrl
                },
                currentStallTimeoutMs = {
                    com.androidharness.app.agent.StreamRetrier.stallTimeoutMs(settings.settings.first().streamStallTimeoutSeconds)
                },
        )

    val engine: AgentEngine = AgentEngine(
        providerFactory = { routedProvider() },
        registry = registry,
        checkpointer = checkpoints,
        imageStore = images,
        linuxEnv = linuxEnv,
        shizuku = shizuku,
        skills = skills,
        resolveConfiguration = { configuration.load(it) },
        pluginHooks = pluginHooks,
        markBufferedToolCalls = { settings.markBufferedToolCalls(it) },
        markFileBlocksDeclined = { settings.markFileBlocksDeclined(it) },
        learnContextLimit = { key, tokens -> settings.learnContextLimit(key, tokens) },
        learnedCharsPerToken = { settings.settings.first().learnedCharsPerToken },
        learnCharsPerToken = { key, ratio -> settings.learnCharsPerToken(key, ratio) },
        functionalProviders = { providers.providers.first() },
        functionalApiKey = { providers.apiKey(it) },
        worldBookFallbacks = {
            com.androidharness.app.data.WorldBook.fallbacks(
                workspace.appPrivateRoot, java.io.File(appContext.filesDir, "skills"),
                workspace.sharedFolder,
                java.io.File(workspace.sharedFolder.parentFile, "AndroidHarness"))
        },
        todoStore = todoStore,
        repoMap = repoMap,
        cavemanSettings = { settings.settings.first().also { cavemanSettings.set(it); disabledSkills.set(it.disabledSkills) } },
        configuredSubagent = {
            com.androidharness.app.agent.SubagentConfiguration.configured(
                settings.settings.first(), providers.providers.first(), providers::apiKey,
            )?.let { connection ->
                com.androidharness.app.agent.SubagentConnection(
                    providers.resolveHarnessConfig(connection.config), connection.apiKey,
                )
            }
        },
        prepareGitHub = { github.refreshIfNeeded() },
        deviceAccess = deviceAccess,
        universalMemory = memory,
        chatOnlyTools = listOf(com.androidharness.app.tools.ReadChatTextTool(sessions::messages),
            com.androidharness.app.tools.ReadScreenTool(),
            com.androidharness.app.tools.ViewChatImageTool(images),
            com.androidharness.app.tools.BrowserReadTool(browser),
            com.androidharness.app.tools.SearchChatsTool { query, fuzzy, limit, offset ->
                sessions.searchRecallMessages(query, fuzzy, limit, offset)
            }.apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.RecentChatsTool(sessions.sessions).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.ReadChatSnippetTool(sessions::messages, sessions::session).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.OfferCodeHandoffTool(),
            com.androidharness.app.tools.GitHubApiTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubSearchTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubFileTool(fetchClient) { github.accessToken() }) +
            // Resolved on each call: the manager is declared below.
            com.androidharness.app.tools.ReminderTools.all({ reminders }, { clockAlarms }),
        remindersEnabled = { settings.settings.first().chatRemindersEnabled },
        imageText = imageText,
        imageTextEnabled = { settings.settings.first().readImageText },
        // No-backup storage: snapshots hold prompt text, and a restored
        // chat on a new device rebuilds them once instead of importing
        // another device's frozen bytes.
        prefixSnapshotDir = java.io.File(appContext.noBackupFilesDir, "prefix-snapshots"),
        keepalivePrefixDir = java.io.File(appContext.noBackupFilesDir, "keepalive-prefix"),
    )
    val runManager = com.androidharness.app.agent.RunManager(
        context = appContext,
        engine = engine,
        sessions = sessions,
        checkpoints = checkpoints,
        workspace = workspace,
        linuxEnv = linuxEnv,
        settings = settings,
        todoStore = todoStore,
        providers = providers,
        mcp = mcp,
        repoMap = repoMap,
        chatModels = chatModels,
        canRun = runtimePolicy::canRun,
    )
    val cacheKeepalive = com.androidharness.app.agent.CacheKeepaliveManager(appContext, this)
    init {
        sessions.onSessionsDeleted = { ids -> ids.forEach { engine.invalidateFrozenSystem(it) } }
        sessions.onSessionForked = { from, to -> engine.copyPrefixSnapshots(from, to) }
        chatBackup.onChatCopied = { from, to -> engine.copyPrefixSnapshots(from, to) }
        runManager.cacheKeepaliveCancel = { reason, sessionId -> cacheKeepalive.cancel(reason, sessionId) }
        engine.cacheKeepaliveDiagnostic = cacheKeepalive::diagnosticDetail
        engine.activityEventSink = runManager::handleActivityEvent
        runCatching { cacheKeepalive.recoverOnForeground() }
        runCatching { dailyBackup.migrateOnForeground() }
        runManager.cacheKeepaliveSchedule = { sessionId, config, inputTokens ->
            cacheKeepalive.scheduleAfterMainTurn(sessionId, config, inputTokens)
        }
    }
    val githubRepositories = com.androidharness.app.github.GitHubWorkspaces(this)
    val automation = com.androidharness.app.automation.AutomationManager(this)
    val reminders = com.androidharness.app.reminders.ReminderManager(appContext)
    val clockAlarms = com.androidharness.app.reminders.ClockAlarms(appContext)
    val projectDeletion = com.androidharness.app.workspace.ProjectDeletion(this)
    internal var telegram = com.androidharness.app.telegram.TelegramManager(this)
    val interactiveTerminal = com.androidharness.app.terminal.InteractiveTerminalManager(linuxEnv, runManager)
    val terminal = com.androidharness.app.data.TerminalManager(appContext, linuxEnv, shizuku, runManager, shellRouter, interactiveTerminal)
    val storage = com.androidharness.app.data.storage.StorageManager(this)
    val projectChecks = com.androidharness.app.data.ProjectCheckStore(appContext, terminal)

    /**
     * Applies a GitHub token change end-to-end: re-materialize the prefix
     * copies (token file + gitconfig rewrite), then redeploy the shell-tier
     * toolchain so the new auth is live without an app restart.
     */
    val nineRouter by lazy { com.androidharness.app.router.NineRouterManager(appContext, linuxEnv,
        runManager::acquireBackgroundKeepalive, runManager::releaseBackgroundKeepalive, providers, settings,
        routerInUse = {
            val routerIds = providers.providers.first()
                .filter { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) }
                .map { it.id }.toSet()
            runManager.runningSessionIds.value.any { sid ->
                val record = runManager.controls.flow(sid).value
                record.provider?.let { com.androidharness.app.router.NineRouterManager.isRouterProvider(it) } == true ||
                    record.usedProviderIds.any { it in routerIds }
            } || runManager.subagents.runs.value.any { it.status.active && it.providerId in routerIds }
        }) }

    suspend fun refreshGitHubAuth() = linuxEnv.refreshGitHub(shizuku, strict = true)

    init {
        runtimePolicy.start(onBackgroundDisabled = {
            runManager.stopIfBackgroundDisabled()
            if (!runtimePolicy.canRun()) {
                // One unavailable device backend must not disable the policy observer.
                runCatching { telegram.suspendForBackground() }
                runCatching { ftpShare.stop() }
                runCatching { terminal.stopTerminal() }
                runCatching { backgroundProcesses.killAll() }
                AgentService.stop(appContext)
            }
        }, onAvailable = { telegram.restoreIfEnabled() })
        // models.dev thinking-capability catalog: serve the cached copy
        // synchronously, then refresh in the background (daily cadence).
        com.androidharness.app.llm.ModelsDev.load(appContext)
        ioScope.launch {
            combine(settings.settings, providers.providers) { saved, available -> saved to available.map { it.id }.toSet() }
                .collect { (saved, availableIds) ->
                    val selected = listOf(saved.activeProviderId, saved.planningProviderId, saved.executionProviderId, saved.subagentProviderId, saved.assistantProviderId)
                    if (selected.any { it != null && (com.androidharness.app.local.LocalModelCatalog.isLocal(it) || com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it)) && it !in availableIds }) {
                        settings.clearMissingLocalProviderSelections(availableIds)
                    }
                }
        }
        ioScope.launch {
            // Chats that held several workspaces before projects existed each move into a project of their own.
            runCatching { workspace.adoptUnfiledChats() }
        }
        ioScope.launch {
            // Learned wire per Harness model (chat vs anthropic vs responses),
            // persisted by the first-request probe; mirrored into memory so
            // every request path reads it synchronously.
            providers.harnessWires.collect { com.androidharness.app.llm.HarnessProvider.pins = it }
        }
        ioScope.launch {
            // Restore routes before fetching; failed refreshes leave the cache intact.
            providers.providers.first()
            val result = runCatching {
                com.androidharness.app.llm.ModelCatalog.listModels(
                    com.androidharness.app.llm.HarnessProvider.config,
                    com.androidharness.app.llm.HarnessProvider.KEYLESS,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                android.util.Log.e("HarnessApp", "model catalog refresh failed", it)
            }.getOrNull()
            when (result) {
                is com.androidharness.app.llm.ModelCatalog.Result.Models ->
                    providers.saveCatalog(com.androidharness.app.llm.HarnessProvider.ID, result.models)
                is com.androidharness.app.llm.ModelCatalog.Result.Failed, null -> Unit
            }
        }
        ioScope.launch {
            runCatching { com.androidharness.app.llm.ModelsDev.refresh(appContext) }
                .onFailure {
                    if (it is CancellationException) throw it
                    android.util.Log.e("HarnessApp", "models.dev refresh failed", it)
                }
        }
        ioScope.launch {
            settings.settings.collect {
                disabledSkills.set(it.disabledSkills)
                cavemanSettings.set(it)
                jadxMcpEnabled.set(it.jadxMcpEnabled)
                if (!it.jadxMcpEnabled) jadx.shutdown()
                // The search key store moved to per-provider slots; attribute
                // the pre-split key to whichever provider was active first.
                if (searchKeyMigrated.compareAndSet(false, true)) {
                    keys.migrateLegacySearchKey(it.webSearchProvider)
                }
                webSearchProvider.set(it.webSearchProvider)
                disabledSearchProviders.set(it.disabledSearchProviders)
            }
        }
        ioScope.launch {
            workspace.current.collect { fs ->
                projectSkillsDir = fs.shellRoot?.resolve(".harness/skills")
            }
        }
        // Regenerate the linker shims the moment the environment is ready: an
        // older format (broken argv[0] for coreutils applets) must not survive
        // an app update, and the header check makes this a no-op when current.
        ioScope.launch {
            linuxEnv.state.collect {
                if (it is com.androidharness.app.data.env.EnvState.Ready) {
                    // runCatching per emission: one failure must not kill
                    // the collector, the next Ready state retries.
                    runCatching { linuxEnv.ensureShims() }
                        .onFailure { e -> android.util.Log.e("HarnessApp", "ensureShims failed", e) }
                }
            }
        }
        // Eagerly deploy the shell-user toolchain copy the moment both the
        // Linux environment and Shizuku are ready, so every tier works from
        // the first command (foreground shell, background spawn, terminal).
        ioScope.launch {
            // include serviceState so a retry fires once the user service binds
            combine(linuxEnv.state, shizuku.state, shizuku.serviceState) { e, s, v -> Triple(e, s, v) }
                .collect { (e, s, v) ->
                    if (e is com.androidharness.app.data.env.EnvState.Ready &&
                        s == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                        v.isReady
                    ) {
                        runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                            .onFailure {
                                if (it is CancellationException) throw it
                                android.util.Log.e("HarnessApp", "shell deploy failed", it)
                            }
                    }
                }
        }
        // Self-heal prefixes installed by older builds: relink dangling
        // termux-absolute symlinks, rewrite Termux shebangs, resume installs
        // that were interrupted and reinstall packages whose binaries
        // vanished. Silent when the prefix is already healthy; network
        // failures never demote a Ready environment (retried next launch).
        ioScope.launch {
            val repaired = runCatching { linuxEnv.repairIfNeeded() }
                .onFailure {
                    if (it is CancellationException) throw it
                    android.util.Log.e("HarnessApp", "environment repair failed", it)
                }.getOrNull()
            // A repair changes prefix content (reinstalled pip, rewritten
            // shebangs) without necessarily changing the package-set hash, and
            // StateFlow conflates the unchanged Ready state so the deploy
            // collector above never re-fires, re-stage the shell-tier copy
            // explicitly so it picks the fixes up.
            if (repaired != null &&
                shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                shizuku.serviceState.value.isReady
            ) {
                runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        android.util.Log.e("HarnessApp", "shell deploy after repair failed", it)
                    }
            }
        }
    }
}
