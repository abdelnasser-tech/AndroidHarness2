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
    /** Chat section: no plugin configuration is loaded, so plugins are never active here. */
    val chatSection: Boolean = false,
    val appVersion: String? = null,
    val linuxPackageCount: Int? = null,
    val linuxPrefix: String? = null,
    val tmpPrefix: String? = null,
    val tmpDeployed: Boolean = false,
    val selectedModel: String? = null,
    val subagentsEnabled: Boolean = true,
    val backgroundSubagents: Boolean = false,
    val autoContinueQuestions: Boolean = true,
    val browserAvailable: Boolean = true,
    val backupSummary: String? = null,
    val notificationsAllowed: Boolean? = null,
    val batteryExempt: Boolean? = null,
    val runInBackground: Boolean = true,
    val cacheKeepalive: String? = null,
    val sshWorkspace: Boolean = false,
    /** Per-component update status; empty when the caller did not gather it. */
    val managedComponents: List<ManagedComponentLine> = emptyList(),
    /** Clock for relative ages in [managedComponents]; injected for tests. */
    val nowMs: Long = 0,
) {
    data class McpLine(val name: String, val state: String, val tools: Int = 0, val error: String? = null)

    /** Root can actually serve a protected-path command right now. */
    val rootUsable: Boolean get() = rootReady && rootAllowed && !paused &&
        accessMode in setOf("Auto", "Root", "Both")

    fun render(): String = buildString {
        append("Capabilities (derived live; recheck after any connection change, never claim inability without this):\n")
        append("- Identity: AndroidHarness 2 (AH2), Abdelnasser fork abdelnasser-tech/AndroidHarness2 based on Sanuu7/AndroidHarness 096fcfd2 Dec 19 2026 MIT, package com.androidharness.app2 arm64-v8a. Unlimited by design, no artificial caps, never shrink potential. Strength first: routes to try before any limit claim are direct tools, root and Shizuku shell, dumpsys, databases and app data, intents and providers, JADX decompile, plugins, MCP, skills, memory and worldbook, web. UI automation is a last resort, not forbidden. Limits only when proven hard limits with evidence: provider rejection, model context or request size, Android platform rules, imminent crash prevention. Policy caps that shrink potential are not limits; name them honestly and route around them.\n")
        append("- Self-model rule: env_status is the source of truth and uses the same records Settings shows. Dynamic facts ride this tool result, not the frozen prefix. Before claiming cannot, missing, not installed, no access, a hard limit, or that the user must test, check env_status and alternate routes. Distinguish not installed, not on PATH, wrong UID, permission denied, provider unsupported, and unknown. A proven limit names the exact check and unlock; an unproven limit is unknown.\n")
        append("- Model: the capability manifest in the identity section of this request is authoritative for the running model: type, thinking, tools, images, audio, files, and context, each confirmed, unconfirmed, unsupported, or unknown. ")
        append(selectedModel?.let { "Settings selected model: $it. " } ?: "Settings selected model: unknown here. ")
        append("Attached image blocks are directly visible when the manifest confirms images; never read_file a PNG to see it. Unknown image support routes to read_screen, zoom_chat_image, OCR, or a vision tool. Non-chat model types are labeled and are not normal chat.\n")
        append("- Tools: attached schemas are authoritative for this request. A deferred-index name is loadable with tool_search, not absent; existing chats keep their frozen tool list across updates and new schemas apply only in a new chat, never adopted into an existing chat. ask_user is a tappable card, and a confident bounded numbered choice is carded deterministically by the harness even when ask_user is deferred. Subagents: ")
        append(if (subagentsEnabled) "enabled" else "disabled by the user")
        append(", background subagents ").append(if (backgroundSubagents) "on" else "off")
        append("; subagents cannot ask the user directly, the parent cards the question. shell_background plus bg_list waits for long work. Large tool output spills losslessly; read_tool_output retrieves it. Questions auto-continue: ")
        append(if (autoContinueQuestions) "on" else "off").append(".\n")
        append("- Route hierarchy, always in this order: 1 direct tool, API, connector, MCP, or plugin. 2 files, databases, app data, logs, dumpsys, package and UID probes via app, root, or Shizuku shell. 3 intents, deep links, content providers, settings commands, service and activity manager commands. 4 accessibility semantic actions or read-only UI hierarchy where actually available. 5 screenshot vision or OCR for verification. 6 coordinate taps, swipes, and text input UI automation only as a last resort after the routes above were checked or proven unavailable or unsafe, with foreground app verified, bounded steps, stop on app change, and result verified by non-UI evidence where possible. Before UI automation, state internally which direct routes were checked.\n")
        append("- Which app handles an intent or file type (e.g. VIEW .mkv): call intent_handlers (PackageManager query, deduped, milliseconds). Never scrape dumpsys package / pm dump output for handlers: it is slow, repeats filter blocks, and dies with SIGPIPE (exit 141) under head/grep.\n")
        append("- Root network verification: with usable root, testing as another app is not a hard limit. Resolve the package UID (dumpsys package or cmd package), then run probes dropped to that UID where the device tools allow it: setuidgid, runuser, nsenter, or app_process routes, verifying with id first. Check system-resolver DNS and direct DNS, TCP and TLS connect, iptables or nft owner-match counters before and after, and logcat or netd evidence. Do not change firewall rules for a probe; counters are read-only evidence. Real caveats are DoH, DoT, QUIC, TLS SNI and CDN shared IPs, app-internal extension behavior, and SELinux or data-access limits. User retest inside the app is confirmation, not the only definitive proof when UID probe, counters, and app UI evidence agree. Inconclusive classes stay inconclusive: unknown host can mean resolver context, hosts namespace, Private DNS, or owner-drop DNS policy; TCP timeout can mean owner drop, shared CDN IP filtering, or silent middlebox; ping failure proves little where ICMP is filtered. Name resolver context, hosts namespace, Private DNS state, owner counters, and timeout class before calling a probe proof or failure.\n")
        append("- Device incident playbook: memory first. On freeze, reboot, crash, panic, or ANR tasks, search memories and worldbook for prior incidents, mistake log, protected daemons and processes, and device quirks before shell work, and cite matches or none. Then parallel batches: uptime, btime, boot reason, dropbox, tombstones, ANR subjects and blocked stacks, preserved panic captures, dmesg, exit-info, memory and PSI, thermal, jobscheduler triggers, module.prop versions, service.d scripts, daemons and CPU. Audit AH2 and its own scripts, daemons, and log spam as suspects first.\n")
        append("- Incident claim discipline: separate incidents by date and boot. A prior boot's blocked stack never proves a later panic without same-boot evidence. Label VERIFIED, INFERRED, UNPROVEN. Action ladder: read-only checks, then reversible mitigation with backup, rollback, and live verification (service registered, CPU drop, state change), no second confirmation when asked to fix. Ask only for install, update, reboot, settings, per-app battery, destructive, or reboot-class actions with exact risk named. Prepared but undeployed is not closure when a safe reversible verified mitigation exists. Bound incident shell output, retrieve spills, state omissions, never recursive grep over /data/local/tmp.\n")
        append("- Structured incident memory: record symptom, evidence path, boot id, pattern key, fix path, rollback, and status; rules carry supersedes with timestamps. Device-incident and limit-claim playbooks are on-demand skills, loaded when needed, never always-on worldbook or per-turn preflight. New guidance, system blocks, and tool descriptions apply in new chats only, never adopted into an existing chat; existing chats keep their frozen prefix.\n")
        append("- Action classification informs the ladder and logging, never auto-approves: sed -i and setprop ctl.start are not automatically reversible or safe. Gated actions: install, update, reboot, settings, per-app battery, destructive, messaging, spending, and protection changes. User-authorized UI tasks proceed under UI-automation-last-resort routing.\n")
        append("- Root module inventory: an empty pm path for one manager package proves only that package is absent. With root, read /data/adb/modules/*/module.prop for every module (id, name, version, versionCode, author, description), check manager package alternatives, and distinguish userspace tools from kernel components: ksud version is not the KernelSU driver version, a Vector or LSPosed module version is not its manager app version. Never report a module version not obtained while its module.prop is readable.\n")
        append("- Freeze and reboot capture: a script run manually after a freeze or reboot captures post-reboot state only. It cannot identify which process or mount owned the freeze at freeze time. Live identification needs capture during the freeze or a persistent lightweight watcher installed only with user approval. Never claim a post-reboot script proves the freeze owner.\n")
        append("- Screenshot verification: screencap or read_screen plus image read, zoom_chat_image, OCR, or vision route, and uiautomator hierarchy where permitted. Never save a screenshot and claim it is unread as a limit when an image route is available; read it or name the exact route that failed.\n")
        append("- Browser: ").append(if (browserAvailable) "in-app browser tools available when attached or loadable; browser_read and browser screenshot verify rendered pages" else "not available in this run")
        append(". Backup/restore: ").append(backupSummary ?: "state unknown here; check Settings, Backup, Daily automatic backups and Copy diagnostics")
        append(". Notifications allowed: ").append(notificationsAllowed?.toString() ?: "unknown")
        append("; run in background and wake lock setting: ").append(runInBackground)
        append("; battery optimization exempt: ").append(batteryExempt?.toString() ?: "unknown")
        append(". WorkManager and foreground work survive within Android Doze and force-stop limits; force-stop blocks background work until reopen. Cache keepalive: ")
        append(cacheKeepalive ?: "see cache diagnostics").append(". SSH workspace: ").append(sshWorkspace).append(".\n")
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
        append("- Plugins: ").append(if (plugins.isEmpty()) "none installed" else plugins.joinToString(". ")).append(". ")
        if (chatSection) {
            append("Plugins apply in Code chats only; none is active in this Chat, so do not use plugin skills, tools, or MCP servers here.\n")
        } else {
            append("Enabled plugin skills, tools, and MCP servers are used automatically when relevant, without the user naming them: ")
                .append("scan the skill catalog and deferred tool index each task, load a matching skill with skill_view, load a deferred plugin or MCP tool with tool_search at history end, then call it. ")
                .append("Disabled, pending-approval, or failed plugins are not used; their state and reason are named above or in app_plugins. ")
                .append("Approval is only for installing, updating, managing, or building plugin tools, never for using an already enabled one.\n")
        }
        append("- JADX APK analysis: ").append(when {
            jadxVersion == null -> "not installed"
            !jadxEnabled -> "installed $jadxVersion but the Enable APK Analysis toggle is off"
            jadxRunning -> "installed $jadxVersion, server running"
            else -> "installed $jadxVersion, enabled, starts on demand in Code chats; auto-updates when idle if its toggle is on"
        }).append(". CodeGraph: ").append(codeGraphVersion?.let { "installed $it" + if (codeGraphUpdate) " (update available; auto-update installs it when enabled and no run is active)" else "" } ?: "not installed").append(".\n")
        append("- 9Router: ").append(nineRouterPhase?.let { "$it" + (nineRouterVersion?.let { v -> ", version $v" } ?: "") + ", auto-update " + if (nineRouterAutoUpdate) "on" else "off" } ?: "not set up")
            .append(". GPU runtime: ").append(gpuPhase ?: "unknown")
            .append(". Local models installed: ").append(localModelsInstalled)
            .append(", loaded: ").append(localModelLoaded ?: "none").append(".\n")
        if (managedComponents.isNotEmpty()) {
            append("- Managed components and how each updates (automatic means an existing install updates itself under its toggle/policy, never a first install and never during a run; manual means only the user starts it, do not promise it will update itself):\n")
            managedComponents.forEach { line ->
                append("  - ").append(line.render(nowMs)).append('\n')
            }
        }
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
        if (codeGraphVersion == null) add("Use CodeGraph tools: not installed. Unlock: user installs CodeGraph in settings once (large download); updates then install automatically when idle if its auto-update toggle is on (the default).")
        if (!memoryEnabled) add("Use long-term memory: memory is off in settings. Unlock: user enables it, or use workspace notes.")
        if (!worldBookEnabled) add("Use worldbook entries: worldbook is off in settings. Unlock: user enables it.")
        if (!summaryEnabled) add("Auto-compact long chats: summary is off, so context fills until the provider limit. Unlock: user enables Conversation Summary.")
        if (!chatRecallEnabled) add("Search other chats: conversation recall is off for this session (personalization/history settings). Unlock: user enables personalization for this chat; do not guess alternate tool names.")
    }
}
