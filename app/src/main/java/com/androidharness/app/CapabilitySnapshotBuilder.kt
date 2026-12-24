package com.androidharness.app

import android.content.Context
import kotlinx.coroutines.flow.first

/**
 * Live capability self-model for env_status, extracted from
 * [AppContainer] (god-object slice 2) with no behavior change: the
 * snapshot is derived on each call, never cached, and every field,
 * wording, and evaluation order is verbatim, so env_status output is
 * byte-identical for the same state. Managers are providers because
 * several are declared later in the container than the tool registry
 * that first references the snapshot; each provider is only invoked
 * when a snapshot actually runs, exactly as the direct property
 * reads behaved before.
 */
class CapabilitySnapshotBuilder(
    private val appContext: Context,
    private val deviceAccess: () -> com.androidharness.app.data.env.DeviceAccessManager,
    private val settings: () -> com.androidharness.app.data.SettingsRepository,
    private val mcp: () -> com.androidharness.app.tools.mcp.McpManager,
    private val pluginManager: () -> com.androidharness.app.plugins.PluginManager,
    private val sessions: () -> com.androidharness.app.data.SessionRepository,
    private val dhizuku: () -> com.androidharness.app.data.env.DhizukuManager,
    private val linuxEnv: () -> com.androidharness.app.data.env.LinuxEnvironmentManager,
    private val jadx: () -> com.androidharness.app.data.env.JadxManager,
    private val jadxMcpEnabled: () -> Boolean,
    private val codeGraph: () -> com.androidharness.app.data.env.CodeGraphManager,
    private val nineRouter: () -> com.androidharness.app.router.NineRouterManager,
    private val localModels: () -> com.androidharness.app.local.LocalModelManager,
    private val skills: () -> com.androidharness.app.skills.SkillStore,
    private val providers: () -> com.androidharness.app.data.ProviderRepository,
    private val dailyBackup: () -> com.androidharness.app.data.DailyBackupManager,
    private val shizuku: () -> com.androidharness.app.data.env.ShizukuManager,
    private val managedComponents: () -> ManagedComponents,
) {
    /** Live capability self-model for env_status; derived, never cached. */
    suspend fun snapshot(
        sessionId: String?,
        workspace: com.androidharness.app.workspace.WorkspaceFs? = null,
    ): com.androidharness.app.data.env.CapabilitySnapshot {
        val prefs = deviceAccess().preferences.value
        val device = deviceAccess().environmentForAgent(null, sessionId)
        val app = settings().settings.first()
        val statuses = mcp().statuses.value
        val pluginRecords = runCatching { pluginManager().store.list() }.getOrDefault(emptyList())
        val chatSection = sessionId?.let { sessions().session(it) }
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
            dhizukuState = dhizuku().state.value.status.name,
            paused = device.paused,
            phoneControlAllowed = device.phoneControlAllowed,
            linuxReady = linuxEnv().isReady,
            storageGranted = linuxEnv().storageAccessGranted,
            mcp = mcp().servers.value.map { server ->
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
                workspace?.let { runCatching { pluginManager().workspaceScope(it) }.getOrNull() },
                chatSection = chatSection,
            ),
            chatSection = chatSection,
            jadxVersion = jadx().state.value.version,
            jadxEnabled = jadxMcpEnabled(),
            jadxRunning = jadx().state.value.running,
            codeGraphVersion = codeGraph().state.value.version,
            codeGraphUpdate = codeGraph().state.value.updateAvailable,
            nineRouterPhase = nineRouter().state.value.phase.name,
            nineRouterVersion = nineRouter().state.value.installedVersion,
            nineRouterAutoUpdate = nineRouter().state.value.autoUpdate,
            gpuPhase = localModels().gpuSupport.state.value.phase.name,
            localModelsInstalled = localModels().installed.value.size,
            localModelLoaded = localModels().loaded.value,
            settingsTools = true,
            memoryEnabled = app.memoryEnabled,
            worldBookEnabled = app.worldBookEnabled,
            // "Skills available" must not count Settings-disabled ones.
            skillsCount = runCatching { skills().list().count { it.enabled } }.getOrDefault(0),
            deferTools = app.deferTools,
            summaryEnabled = app.summaryEnabled,
            appUid = android.os.Process.myUid(),
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            linuxPackageCount = linuxEnv().installedPackages().size,
            linuxPrefix = linuxEnv().prefix.absolutePath,
            tmpPrefix = linuxEnv().tmpPrefix,
            tmpDeployed = shizuku().isTmpPrefixDeployed(linuxEnv().deployedTag()),
            chatRecallEnabled = sessionId?.let { sessions().session(it) }
                ?.let { com.androidharness.app.data.ConversationConfig.decode(it.conversationJson).personalizationEnabled }
                ?: true,
            selectedModel = run {
                val provider = providers().providers().first()
                    .firstOrNull { it.id == app.activeProviderId }
                val model = app.activeModel ?: provider?.model
                listOfNotNull(provider?.name, model).joinToString(" / ").ifBlank { null }
            },
            subagentsEnabled = app.subagentsEnabled,
            backgroundSubagents = app.backgroundSubagents,
            autoContinueQuestions = app.autoContinueQuestions,
            browserAvailable = true,
            backupSummary = dailyBackup().settings().value.let { b ->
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
            managedComponents = runCatching { managedComponents().lines(app, pluginRecords) }
                .getOrDefault(emptyList()),
            nowMs = System.currentTimeMillis(),
        )
    }
}
