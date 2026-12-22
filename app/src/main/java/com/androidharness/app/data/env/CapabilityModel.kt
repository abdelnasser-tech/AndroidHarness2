package com.androidharness.app.data.env

/**
 * The agent's self-model, derived from live state at call time and rendered
 * on demand (env_status), never baked into the frozen prompt where it would
 * go stale and churn the prefix. Every line is computed from the snapshot
 * fields, so a capability claim can only be as wrong as the snapshot, and
 * the cannot/unlock lines name the exact step that changes the answer.
 * Gathering lives in HarnessApp; this file is pure and unit-tested.
 */
data class CapabilitySnapshot(
    val accessMode: String,
    val rootReady: Boolean,
    val rootState: String,
    val rootAllowed: Boolean,
    val temporaryRoot: Boolean,
    val shizukuReady: Boolean,
    val shizukuUid: Int?,
    val dhizukuState: String,
    val paused: Boolean,
    val phoneControlAllowed: Boolean,
    val linuxReady: Boolean,
    val storageGranted: Boolean,
    val mcp: List<McpLine> = emptyList(),
    val plugins: List<String> = emptyList(),
    val jadxVersion: String? = null,
    val jadxEnabled: Boolean = false,
    val jadxRunning: Boolean = false,
    val codeGraphVersion: String? = null,
    val codeGraphUpdate: Boolean = false,
    val nineRouterPhase: String? = null,
    val nineRouterVersion: String? = null,
    val nineRouterAutoUpdate: Boolean = true,
    val gpuPhase: String? = null,
    val localModelsInstalled: Int = 0,
    val localModelLoaded: String? = null,
    val settingsTools: Boolean = false,
    val memoryEnabled: Boolean = true,
    val worldBookEnabled: Boolean = true,
    val skillsCount: Int = 0,
    val deferTools: Boolean = true,
    val summaryEnabled: Boolean = true,
    val appUid: Int? = null,
    /** Conversation recall (search_chats trio) offered in this session. */
    val chatRecallEnabled: Boolean = true,
    val appVersion: String? = null,
    val linuxPackageCount: Int? = null,
    val linuxPrefix: String? = null,
    val tmpPrefix: String? = null,
    val tmpDeployed: Boolean = false,
) {
    data class McpLine(val name: String, val state: String, val tools: Int = 0, val error: String? = null)

    /** Root can actually serve a protected-path command right now. */
    val rootUsable: Boolean get() = rootReady && rootAllowed && !paused &&
        accessMode in setOf("Auto", "Root", "Both")

    fun render(): String = buildString {
        append("Capabilities (derived live; recheck after any connection change, never claim inability without this):\n")
        append("- Shell: app UID by default in app workspaces; access=\"shizuku\" pins the privileged shell, access=\"root\" pins UID 0. ")
        append("A command naming another app's private data (/data/data/<pkg>, /data/user/0/<pkg>) or /data/system auto-routes to root when root is ready and allowed; explicit access and Normal/Shizuku modes are never overridden. Never invoke su/sudo.\n")
        append("- File tools run as the app UID inside the workspace; they cannot read other apps' private data. ")
        append("Use copy_protected_file to copy a protected file or folder into the workspace binary-safe: copy a database or store out before parsing it with workspace tools.\n")
        append("- Private-data recipe: find dataDir with shell access=\"shizuku\" dumpsys package <pkg> | grep dataDir; list with shell access=\"root\" ls /proc/1/root<dataDir>; copy the store folder (data.mdb plus -wal/-lock sidecars) with copy_protected_file into a workspace snapshot; parse only the copy. A live copy of a running app's store can be inconsistent, prefer copying while the app is stopped or treat results as a snapshot.\n")
        append("- Root: ").append(rootState).append("; ready=").append(rootReady)
            .append(", allowed for this project/chat=").append(rootAllowed)
            .append(", temporary mode=").append(temporaryRoot)
            .append(", access mode=").append(accessMode)
            .append(", privileged paused=").append(paused).append(".\n")
        append("- Verified UIDs per transport: direct root=").append(if (rootReady) "0" else "not connected")
            .append(", Shizuku/Wireless ADB=").append(shizukuUid?.toString() ?: "not verified")
            .append(", file tools/app=").append(appUid?.toString() ?: "app UID")
            .append(". A UID 0 Shizuku runner can enter app-private data; a UID 2000 shell cannot. Judge by the verified UID, not the transport name.\n")
        append("- Shizuku/Wireless ADB: ready=").append(shizukuReady)
            .append(", UID=").append(shizukuUid?.toString() ?: "not verified")
            .append(". Dhizuku (Device Owner, its own domain, not root): ").append(dhizukuState).append(".\n")
        append("- Phone control: ").append(if (phoneControlAllowed) "allowed in this chat" else "not yet allowed; first control command shows the user a card, a refusal is final for the run").append(".\n")
        appVersion?.let { append("- App version: ").append(it).append(".\n") }
        append("- Linux userspace: ").append(if (linuxReady) "installed" else "not installed")
            .append(linuxPackageCount?.let { " ($it packages, same installedPackages record Settings shows)" } ?: "")
            .append("; all-files storage: ")
            .append(if (storageGranted) "granted" else "not granted").append(".\n")
        append("- Shell routes differ, judge tools per route, never from one shell's PATH: ")
            .append("app Linux shell and direct root both use the app prefix ")
            .append(linuxPrefix ?: "(unknown)")
            .append("/bin via linker bash with shims, so python3/pip/node/npm/git/gh resolve there when installed; ")
            .append("Shizuku/Wireless ADB uses the deployed copy ")
            .append(tmpPrefix ?: "(unknown)")
            .append("/bin when deployed (deployed=").append(tmpDeployed).append("), ")
            .append("the app prefix when its verified UID is 0, and bare /system/bin/sh with no toolchain PATH ")
            .append("when UID 2000 has no deployed copy, because UID 2000 cannot enter app-private storage; ")
            .append("Dhizuku is Device Owner only, not a toolchain shell. ")
            .append("A tool missing in one route is not installed only if env_status says so for every route; ")
            .append("otherwise try the app shell, root, or the full prefix path, and distinguish not installed ")
            .append("from not on PATH, not executable under that UID, and W^X/linker restrictions.\n")
        if (mcp.isEmpty()) append("- MCP servers: none configured.\n")
        else {
            append("- MCP servers:\n")
            mcp.forEach { line ->
                append("  - ").append(line.name).append(": ").append(line.state)
                if (line.tools > 0) append(", ").append(line.tools).append(" tools")
                line.error?.takeIf { it.isNotBlank() }?.let { append(" (").append(it.take(160)).append(")") }
                append('\n')
            }
        }
        append("- Plugins installed: ").append(if (plugins.isEmpty()) "none" else plugins.joinToString(", ")).append(".\n")
        append("- JADX APK analysis: ").append(when {
            jadxVersion == null -> "not installed"
            !jadxEnabled -> "installed $jadxVersion but the Enable APK Analysis toggle is off"
            jadxRunning -> "installed $jadxVersion, server running"
            else -> "installed $jadxVersion, enabled, starts on demand in Code chats"
        }).append(". CodeGraph: ").append(codeGraphVersion?.let { "installed $it" + if (codeGraphUpdate) " (update available, install is manual)" else "" } ?: "not installed").append(".\n")
        append("- 9Router: ").append(nineRouterPhase?.let { "$it" + (nineRouterVersion?.let { v -> ", version $v" } ?: "") + ", auto-update " + if (nineRouterAutoUpdate) "on" else "off" } ?: "not set up")
            .append(". GPU runtime: ").append(gpuPhase ?: "unknown")
            .append(". Local models installed: ").append(localModelsInstalled)
            .append(", loaded: ").append(localModelLoaded ?: "none").append(".\n")
        append("- Settings: ").append(if (settingsTools) "app_settings_find/app_settings_change can search and change agent settings" else "settings tools unavailable in this run")
            .append(". Memory (global store): ").append(if (memoryEnabled) "on" else "off")
            .append(". Worldbook: ").append(if (worldBookEnabled) "on" else "off")
            .append(". Skills available: ").append(skillsCount).append(" (skill_view loads one).\n")
        append("- Conversation recall: ").append(if (chatRecallEnabled)
            "search_chats (chat history search), recent_chats, and read_chat_snippet are available in Chat and Code; " +
                "call them by those exact names, loading with tool_search first only if the deferred index lists them. " +
                "Cross-mode results follow the history settings"
        else "off for this session").append(".\n")
        append("- Deferred tools: ").append(if (deferTools)
            "on; a tool named in the deferred index is not absent, load its schema with tool_search then call it by exact name"
        else "off; the full catalog attaches").append(".\n")
        append("- Compaction/cache: summary ").append(if (summaryEnabled) "on (ratio-triggered; same-model compaction replays the warm prefix)" else "off")
            .append("; the attached tool list and frozen system stay fixed per chat so the prompt cache stays warm, new tools join the deferred index instead of rewriting history.\n")
        val cannot = cannotLines()
        if (cannot.isNotEmpty()) {
            append("Cannot right now, and the exact unlock:\n")
            cannot.forEach { append("- ").append(it).append('\n') }
        }
    }

    private fun cannotLines(): List<String> = buildList {
        if (!rootUsable) add(when {
            paused -> "Use root or Shizuku: privileged access is paused. Unlock: user resumes it in Settings > Terminal & device."
            accessMode == "Normal" -> "Use root: access mode is Normal. Unlock: user selects Auto, Root or Both in device access settings."
            accessMode == "Shizuku" -> "Use direct root: access mode is Shizuku. Unlock: user selects Auto, Root or Both, or use the privileged shell within its UID."
            !rootReady -> "Read other apps' private data: direct root is not connected ($rootState). Unlock: user grants root in Settings > Terminal & device."
            else -> "Read other apps' private data: root is connected but not allowed for this project/chat. Unlock: user enables root use for this chat/project in device access settings."
        })
        if (!shizukuReady) add("Run ADB-shell system commands: Shizuku/Wireless ADB is not ready. Unlock: user starts Shizuku or pairs Wireless ADB in Settings > Terminal.")
        if (!linuxReady) add("Use bash/git/python/node: Linux userspace is not installed. Unlock: user installs it in Settings > Linux environment; native file tools and toybox sh still work.")
        if (!storageGranted) add("Read shared storage as the app UID: all-files access is not granted. Unlock: user grants it when the app asks; picked folders and the app workspace still work.")
        mcp.filter { it.state != "connected" }.forEach {
            add("Use MCP server ${it.name}: state is ${it.state}" + (it.error?.let { e -> " ($e)" } ?: "") +
                ". Unlock: fix or reconnect it in Configuration; do not claim its tools exist until it connects.")
        }
        if (jadxVersion != null && !jadxEnabled) add("Use JADX tools: installed but disabled. Unlock: user turns on Enable APK Analysis in the CodeGraph settings card.")
        if (jadxVersion == null) add("Use JADX tools: not installed. Unlock: user installs APK Analysis in the CodeGraph settings card.")
        if (codeGraphVersion == null) add("Use CodeGraph tools: not installed. Unlock: user installs CodeGraph in settings (manual, large download).")
        if (!memoryEnabled) add("Use long-term memory: memory is off in settings. Unlock: user enables it, or use workspace notes.")
        if (!worldBookEnabled) add("Use worldbook entries: worldbook is off in settings. Unlock: user enables it.")
        if (!summaryEnabled) add("Auto-compact long chats: summary is off, so context fills until the provider limit. Unlock: user enables Conversation Summary.")
        if (!chatRecallEnabled) add("Search other chats: conversation recall is off for this session (personalization/history settings). Unlock: user enables personalization for this chat; do not guess alternate tool names.")
    }
}
