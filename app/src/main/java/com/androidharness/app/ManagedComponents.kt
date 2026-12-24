package com.androidharness.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AH2-managed component upkeep and env_status lines, extracted from
 * [AppContainer] (god-object slice 1) with no behavior change: same
 * throttles, gates, prefs keys, notes, and call sites. Managers are
 * providers because several are declared later in the container than
 * the first update trigger; each provider is only invoked when a pass
 * or a status snapshot actually runs, exactly as the direct property
 * reads behaved before.
 */
class ManagedComponents(
    private val appContext: Context,
    private val ioScope: CoroutineScope,
    private val settings: com.androidharness.app.data.SettingsRepository,
    private val runsActive: () -> Boolean,
    private val codeGraph: () -> com.androidharness.app.data.env.CodeGraphManager,
    private val jadx: () -> com.androidharness.app.data.env.JadxManager,
    private val localModels: () -> com.androidharness.app.local.LocalModelManager,
    private val nineRouter: () -> com.androidharness.app.router.NineRouterManager,
    private val linuxEnv: () -> com.androidharness.app.data.env.LinuxEnvironmentManager,
    private val mcp: () -> com.androidharness.app.tools.mcp.McpManager,
    private val updateManager: () -> com.androidharness.app.data.update.UpdateManager,
) {
    private val updatesInFlight = AtomicBoolean(false)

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
    fun updates() {
        // Foreground churn can call this repeatedly; one pass at a time.
        if (!updatesInFlight.compareAndSet(false, true)) return
        ioScope.launch {
            try {
                val prefs = appContext.getSharedPreferences("managed_updates", android.content.Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val policy = com.androidharness.app.data.env.ManagedComponentAutoUpdate
                val currentSettings = runCatching { settings.settings.first() }.getOrNull()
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
                val codeGraphState = codeGraph().state.value
                if (codeGraphState.version != null && !codeGraphState.busy &&
                    now - prefs.getLong("codeGraphCheck", 0) >= policy.INTERVAL_MS) {
                    // Timestamp before the attempt: failures wait out the
                    // throttle instead of looping on every foreground.
                    prefs.edit().putLong("codeGraphCheck", now).apply()
                    val checked = runCatching { codeGraph().checkForUpdates() }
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
                            busy = codeGraph().state.value.busy,
                            runsActive = runsActive(),
                            meteredNetwork = metered,
                        )) {
                        val result = runCatching { codeGraph().installOrUpdate() }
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
                val jadxVersion = runCatching { jadx().refresh().version }.getOrNull()
                if (jadxVersion != null && !jadx().state.value.busy) {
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
                        runCatching { jadx().autoUpdateIfAvailable() }
                            .onFailure { BackgroundWork.record("jadx", it) }
                            .onSuccess { BackgroundWork.clear("jadx") }
                    } else if (!autoUpdate && predatesPin && !runsActive() && !metered &&
                        now - prefs.getLong("jadxConverge", 0) >= policy.INTERVAL_MS) {
                        prefs.edit().putLong("jadxConverge", now).apply()
                        runCatching { jadx().installOrUpdate(useLatestRelease = false) }
                            .onFailure { BackgroundWork.record("jadx", it) }
                            .onSuccess { BackgroundWork.clear("jadx") }
                    } else if (metered && (autoUpdate || predatesPin)) {
                        BackgroundWork.record("jadx",
                            "update deferred: metered network, download waits for unmetered")
                    }
                }

                // GPU runtime: converge to the bundled hash when a previous
                // install was orphaned by an app update (see above).
                val gpuState = localModels().gpuSupport.state.value
                val staleGpuRuntime = runCatching {
                    java.io.File(appContext.noBackupFilesDir, "gpu-runtime")
                        .listFiles().orEmpty().any { it.isFile && it.name.endsWith(".so") }
                }.getOrDefault(false)
                // A 404/410 means this build's package was never published;
                // retrying on a timer cannot create it, so automatic converge
                // stops until the user taps Check again or an app update
                // bundles a new hash. Unknown/absent kinds keep old behavior.
                if (gpuState.phase in setOf(
                        com.androidharness.app.local.GpuInstallPhase.NOT_INSTALLED,
                        com.androidharness.app.local.GpuInstallPhase.FAILED,
                    ) && gpuState.failure?.autoRetryAllowed != false && policy.convergeDue(
                        staleInstallPresent = staleGpuRuntime,
                        busy = gpuState.busy,
                        runsActive = runsActive(),
                        lastAttemptMs = prefs.getLong("gpuConverge", 0),
                        nowMs = now,
                        meteredNetwork = metered,
                    )) {
                    prefs.edit().putLong("gpuConverge", now).apply()
                    runCatching { localModels().gpuSupport.install() }
                        .onFailure { BackgroundWork.record("gpu", it) }
                        .onSuccess { BackgroundWork.clear("gpu") }
                }
            } finally {
                updatesInFlight.set(false)
            }
        }
    }


    /**
     * Plain per-component update status for env_status. Every value comes
     * from the same state Settings shows; nothing here triggers a check or
     * a download. The mode names the real policy per component (see
     * [updates] for the automatic paths and why the rest
     * stay manual).
     */
    fun lines(
        app: com.androidharness.app.data.AppSettings,
        pluginRecords: List<com.androidharness.app.plugins.InstalledPlugin>,
    ): List<com.androidharness.app.data.env.ManagedComponentLine> {
        val auto = com.androidharness.app.data.env.ManagedComponentLine.Mode.AUTO
        val manual = com.androidharness.app.data.env.ManagedComponentLine.Mode.MANUAL
        val converge = com.androidharness.app.data.env.ManagedComponentLine.Mode.CONVERGE
        val managedPrefs = appContext.getSharedPreferences("managed_updates", android.content.Context.MODE_PRIVATE)
        val cg = codeGraph().state.value
        val jx = jadx().state.value
        val router = nineRouter().state.value
        val gpu = localModels().gpuSupport.state.value
        val autoPlugins = pluginRecords.count {
            com.androidharness.app.plugins.PluginAutoUpdatePolicy.willAutoUpdate(it)
        }
        val appUpdate = when (val step = updateManager().step.value) {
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
                lastCheckMs = nineRouter().lastUpdateCheckMs(),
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
                installed = if (linuxEnv().isReady) "${linuxEnv().installedPackages().size} packages" else null,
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
                    if (gpu.failure == com.androidharness.app.local.GpuDownloadFailure.NOT_PUBLISHED)
                        "this build's GPU package is not published yet (HTTP ${gpu.httpCode ?: 404}); " +
                            "automatic retries are stopped, local models run on CPU, Check again in Settings after an app update"
                    else null,
                    BackgroundWork.failures.value["gpu"]?.let { "last background result: $it" },
                ).joinToString("; "),
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "Local models",
                installed = localModels().installed.value.size.takeIf { it > 0 }
                    ?.let { "$it installed" },
                mode = manual,
                note = "multi-GB user-chosen files; never replaced automatically",
            ),
            com.androidharness.app.data.env.ManagedComponentLine(
                name = "MCP servers",
                installed = mcp().servers.value.size.takeIf { it > 0 }
                    ?.let { "$it configured" },
                mode = manual,
                note = "user-configured commands, workspace trust hashes them; npx-style servers " +
                    "resolve latest at launch by their own design",
            ),
        )
    }
}
