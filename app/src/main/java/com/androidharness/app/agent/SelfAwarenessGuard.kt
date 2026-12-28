package com.androidharness.app.agent

/**
 * Self-awareness final guard and UI-automation route guard.
 *
 * AH2 repeatedly claimed hard limits that its own tools disprove:
 * python missing from one shell PATH, a saved screenshot left unread,
 * no way to test network rules as another app despite root, a deferred
 * tool treated as absent. env_status is the authoritative self-model;
 * a limit claim without env_status or alternate-route evidence this
 * turn is sent back once. Proven limits pass: they name the exact
 * check that failed and the unlock.
 *
 * UI automation is the last resort in the route hierarchy. Coordinate
 * taps, swipes, and text input are blocked once per turn until direct
 * routes were checked or the model retries after the warning, which
 * forces it to state internally which routes it checked.
 */
internal object SelfAwarenessGuard {
    /** Per-turn guard state, kept out of the run loop method. */
    class TurnState {
        var envChecked = false
        var alternateRouteUsed = false
        var directRouteChecked = false
        var uiWarned = false
        var selfUsed = false
        var nextStepUsed = false
        var imageBlocked = false
        var memoryChecked = false
        var incidentReprompts = 0
        var userAuthorizedUi = false
        var modulePropChecked = false
        var moduleUsed = false
        var actionLadderReprompts = 0
        /** Successful tool calls this turn, "name arguments", for ladder awareness. */
        val executedActions = mutableListOf<String>()
    }

    fun finalReprompt(
        text: String,
        state: TurnState,
        availableTools: Set<String>,
        userRequest: String = "",
    ): String? {
        // Bounded at two send-backs: a second stalling draft is
        // reprompted with escalation wording, never silently passed;
        // the bound caps the false-positive round tax.
        if (state.actionLadderReprompts < 2) {
            ActionLadderGuard.finalIssue(
                userRequest, text, state.executedActions,
                attempt = state.actionLadderReprompts + 1,
            )?.let {
                state.actionLadderReprompts++
                return it
            }
        }
        if (!state.selfUsed && unsupportedLimit(text, state.envChecked, state.alternateRouteUsed)) {
            state.selfUsed = true
            return reprompt()
        }
        if (state.incidentReprompts < 2) {
            val currentBoot = if (isIncidentDraft(text)) {
                BootEvidenceTagger.current()
            } else null
            incidentFinalIssue(
                text, state.memoryChecked, state.executedActions, currentBoot)?.let {
                state.incidentReprompts++
                return it
            }
        }
        if (!state.moduleUsed && moduleClaimWithoutEvidence(text, state.modulePropChecked)) {
            state.moduleUsed = true
            return moduleReprompt()
        }
        if (!state.nextStepUsed) {
            pendingSafeNextStep(text, availableTools)?.let {
                state.nextStepUsed = true
                return nextStepReprompt(it)
            }
        }
        return null
    }

    fun convertImageCalls(
        calls: List<com.androidharness.app.core.ToolCallData>,
        requestText: String,
        visionAvailable: Boolean,
        availableTools: Set<String>,
        state: TurnState,
    ): List<com.androidharness.app.core.ToolCallData> {
        state.imageBlocked = false
        val req = requestText.lowercase()
        if (listOf("tap ", "swipe", "ui automation", "input tap", "press the button", "click ")
                .any { it in req }) state.userAuthorizedUi = true
        val ocrIntent = listOf("ocr", "extract text", "text in the image", "read the text")
            .any { it in requestText.lowercase() }
        return calls.map { call ->
            if (call.name != "read_file") return@map call
            val path = runCatching {
                (kotlinx.serialization.json.Json.parseToJsonElement(call.argumentsJson)
                    as? kotlinx.serialization.json.JsonObject)
                    ?.get("path")?.let {
                        (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                    }
            }.getOrNull()
            when (imageRoute(call.name, path, visionAvailable, ocrIntent,
                "read_image" in availableTools, "view_image_ocr" in availableTools)) {
                ImageRoute.READ_IMAGE -> call.copy(name = "read_image")
                ImageRoute.OCR -> call.copy(name = "view_image_ocr")
                ImageRoute.BLOCKED -> { state.imageBlocked = true; call }
                ImageRoute.NOT_IMAGE -> call
            }
        }
    }

    fun effectiveBlockedTools(
        calls: List<com.androidharness.app.core.ToolCallData>,
        base: Map<String, String>,
        state: TurnState,
    ): Map<String, String> {
        var result = base
        val uiCalls = calls.filter { isUiAutomation(it.name, it.argumentsJson) }
        if (uiCalls.isNotEmpty() && !state.uiWarned && !state.directRouteChecked &&
            !state.userAuthorizedUi) {
            state.uiWarned = true
            result = result + uiCalls.map { it.name }.distinct()
                .associateWith { uiAutomationWarning() }
        }
        if (state.imageBlocked) {
            result = result + ("read_file" to imageBlockedMessage("the requested image"))
        }
        return result
    }

    fun recordEvidence(
        calls: List<com.androidharness.app.core.ToolCallData>,
        state: TurnState,
        successfulIds: Set<String>? = null,
    ) {
        // Only successful calls count as executed for the action
        // ladder; a failed or approval-denied call deployed nothing.
        calls.filter { successfulIds == null || it.id in successfulIds }
            .forEach { state.executedActions += it.name + " " + it.argumentsJson }
        if (calls.any { it.name == "env_status" }) state.envChecked = true
        if (calls.any { call ->
                val args = call.argumentsJson.lowercase()
                "module.prop" in args || "/data/adb/modules" in args
            }) state.modulePropChecked = true
        if (calls.any { it.name in memoryTools }) state.memoryChecked = true
        if (calls.any { it.name in evidenceTools }) state.alternateRouteUsed = true
        if (calls.any {
                it.name in evidenceTools && !isUiAutomation(it.name, it.argumentsJson)
            }) state.directRouteChecked = true
    }


    val memoryTools = setOf("recall", "search_agent_knowledge", "remember")

    /**
     * Incident final checks from the Dec 23, 2026 disparity comparison:
     * same-boot evidence labeling, action-ladder closure, and
     * memory-first routing. Returns a reprompt or null.
     */
    private fun isIncidentDraft(text: String): Boolean =
        listOf("freeze", "reboot", "panic", "anr", "tombstone", "kernel")
            .any { it in text.lowercase() }

    fun incidentFinalIssue(
        finalText: String,
        memoryChecked: Boolean,
        executedActions: List<String> = emptyList(),
        currentBoot: BootEvidenceTagger.BootTag? = null,
    ): String? {
        val text = finalText.lowercase()
        val incident = isIncidentDraft(finalText)
        val causeClaim = listOf("caused by", "root cause", "the cause was", "because of the")
            .any { it in text }
        // G11/T13 deterministic boot check: evidence cited under a
        // boot_id that is not the current boot must be labeled
        // previous boot with BOTH ids, whatever dates the draft names.
        // Two distinct cited ids with no readable current boot is also
        // a crossing that must be named, never silently conflated.
        if (incident) {
            val cited = BootEvidenceTagger.extractBootIds(finalText)
            val previous = cited.filter { id ->
                BootEvidenceTagger.isPreviousBoot(id, currentBoot)
            }
            val crossingUnnamed = when {
                previous.isNotEmpty() ->
                    "previous boot" !in text ||
                        currentBoot!!.bootId !in cited
                currentBoot == null && cited.size >= 2 ->
                    "previous boot" !in text
                else -> false
            }
            if (crossingUnnamed) {
                val evidenceId = previous.firstOrNull() ?: cited.first()
                val currentId = currentBoot?.bootId ?: cited.last()
                return "\n\nYour previous draft cites evidence from another boot " +
                    "without naming the crossing. Do not send it. Label it " +
                    "\"previous boot\" with both ids (evidence boot_id=$evidenceId, " +
                    "current boot_id=$currentId): a prior boot's blocked stack never " +
                    "proves a later panic without same-boot evidence. Relabel " +
                    "VERIFIED, INFERRED, and UNPROVEN per boot."
            }
            // last_kmsg / dumpstate_lastkmsg are previous-boot by
            // construction; a cause claim resting on them must say so.
            if (causeClaim && BootEvidenceTagger.citesPreviousBootArtifact(finalText) &&
                "previous boot" !in text) {
                val currentId = currentBoot?.bootId ?: "unreadable"
                return "\n\nYour previous draft rests a cause claim on " +
                    "last_kmsg, which is always the previous boot, without " +
                    "saying so. Do not send it. Label it \"previous boot\" " +
                    "with both boot ids (current boot_id=$currentId), or " +
                    "downgrade the current boot's cause to UNPROVEN until " +
                    "same-boot evidence exists."
            }
        }
        // Same-boot: cause claimed across two distinct incident dates
        // without same-boot evidence or an unproven label.
        val dates = Regex("""\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)\s+\d{1,2}\b""")
            .findAll(text).map { it.value }.distinct().count()
        // An UNPROVEN/INFERRED label elsewhere does not exempt a
        // VERIFIED root-cause claim in the same draft.
        val strongClaim = "verified" in text || "root cause" in text
        val labeled = listOf("same boot", "same-boot", "separate incident")
            .any { it in text } ||
            (!strongClaim && listOf("unproven", "inferred").any { it in text })
        if (incident && dates >= 2 && causeClaim && !labeled) {
            return "\n\nYour previous draft transfers evidence across incidents. Do not send it. " +
                "Separate incidents by date and boot: a prior boot's blocked stack never proves a later " +
                "panic without same-boot evidence. Relabel VERIFIED, INFERRED, and UNPROVEN, and name " +
                "which boot each piece of evidence came from."
        }
        // Action ladder: prepared but undeployed, approval unnamed.
        val preparedOnly = listOf(
            "script is prepared", "prepared script", "ready to deploy",
            "next step needs approval", "needs your approval to run",
            "waiting for approval to run",
        ).any { it in text }
        // Exemption requires a specific approval-required action that
        // is actually the pending step; mentioning an approval-class
        // word ("settings change", "destructive") beside a prepared
        // reversible step no longer bypasses the ladder. A step that
        // already executed this turn is not a stall.
        if (preparedOnly && !ActionLadderGuard.specificApprovalPending(finalText) &&
            !ActionLadderGuard.alreadyExecuted(finalText, executedActions)) {
            return "\n\nYour previous draft ends at a prepared but undeployed step. Do not send it. " +
                "Action ladder: if a safe reversible mitigation exists, deploy it now with backup, " +
                "rollback, and live verification, without waiting for a second confirmation. Ask only " +
                "for install, update, reboot, settings, per-app battery, destructive, or reboot-class " +
                "actions, naming the exact approval gate and risk."
        }
        // Memory first: incident findings presented with no memory search.
        val findings = listOf("verified", "root cause", "checked", "evidence shows")
            .any { it in text }
        val memoryCited = listOf("memory", "worldbook", "mistake log", "prior incident", "none matched")
            .any { it in text }
        if (incident && findings && !memoryChecked && !memoryCited) {
            return "\n\nYour previous draft presents incident findings without incident memory. " +
                "Do not send it yet. Search memories and worldbook first for prior incidents, the " +
                "mistake log, protected daemons or processes, and known device quirks, then cite what " +
                "matched or that none did, before shell conclusions."
        }
        return null
    }

    /** Tools whose use this turn counts as capability or direct-route evidence. */
    val evidenceTools = setOf(
        "env_status", "doctor", "tool_search", "shell", "shell_background",
        "device_owner_shell", "read_file", "list_files", "search_files", "grep",
        "copy_protected_file", "read_logcat", "read_screen", "zoom_chat_image",
        "view_chat_image", "browser_read", "web_fetch", "http_request",
        "app_settings_find", "skills_list", "skill_view", "recall", "search_agent_knowledge",
    )

    private val limitPatterns = listOf(
        Regex("""\b(i )?(cannot|can't|can not|unable to|no way to|not possible to)\b"""),
        Regex("""\b(not installed|isn't installed|is missing|no access|access denied|permission denied)\b"""),
        Regex("""\b(hard limit|honest limit|only definitive proof|definitive proof|you (must|need to|have to) (test|retest|check|verify))\b"""),
        Regex("""\b(saved (the )?screenshot|not (visually )?read|haven't read|did not read|unread)\b.*\b(screenshot|image|screen)\b"""),
        Regex("""\b(screenshot|image)\b.*\b(not (visually )?read|unread|saved)\b"""),
        Regex("""\b(does not|doesn't|do not|don't) run as\b"""),
        Regex("""\b(tool|capability) (is )?(not available|unavailable|absent|missing)\b"""),
    )

    /** Phrases that prove the limit was actually checked. */
    private val provenMarkers = listOf(
        "env_status shows", "env_status says", "checked env_status",
        "root is not connected", "root not ready", "not allowed for this",
        "provider reports unsupported", "reported unsupported",
        "tried", "attempted", "counters show", "counter delta",
        "uid probe", "as uid", "id confirmed", "permission card",
        "you declined", "user declined", "force-stop", "doze",
        "unlock:", "exact unlock",
    )

    /**
     * True when [finalText] claims a limit without evidence. Specific
     * known-false patterns are sent back even after env_status unless an
     * alternate route was actually used; generic limits pass once
     * env_status was checked this turn.
     */
    private val attributionMarkers = listOf(
        "user said", "you said", "log shows", "log:", "output:", "output shows",
        "error:", "error message", "quoted", "quote:", "according to",
        "example:", "for example", "transcript", "stderr", "stdout",
    )

    /**
     * Own-voice text. Code fences and blockquotes are exempt only as
     * narrow quoted-source material: a language-tagged fence (code,
     * not a prose conclusion) or a fence/quote attributed to a source
     * (user, log, output, error) in the surrounding lines. A plain
     * fence or unattributed quote presenting the model's own
     * conclusion is own voice — wrapping a stall or limit claim in
     * markdown does not exempt it.
     *
     * Attribution scopes to the whole quoted block: a multi-line
     * blockquote is exempt when any of its lines (or the line before
     * it) carries attribution, and a plain fence right after an
     * attributed quote (allowing one blank line) inherits it.
     *
     * [quotesAreQuotedSource] is for commitment checks only
     * (pendingSafeNextStep): a quoted mention is not the model's own
     * commitment, attributed or not. Stall/limit checks keep the
     * narrow default so markdown cannot hide them.
     */
    fun ownVoice(finalText: String, quotesAreQuotedSource: Boolean = false): String {
        val lines = finalText.lines()
        val out = mutableListOf<String>()
        var inFence = false
        var fenceExempt = false
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                if (!inFence) {
                    val language = trimmed.removePrefix("```").trim()
                    val context = (lines.getOrNull(index - 2).orEmpty() + " " +
                        lines.getOrNull(index - 1).orEmpty() + " " +
                        lines.getOrNull(index + 1).orEmpty()).lowercase()
                    fenceExempt = language.isNotEmpty() ||
                        attributionMarkers.any { it in context }
                    inFence = true
                } else {
                    inFence = false
                    fenceExempt = false
                }
                index++
                continue
            }
            if (inFence) {
                if (!fenceExempt) out += line
                index++
                continue
            }
            if (trimmed.startsWith(">")) {
                // Whole consecutive blockquote block shares attribution.
                var end = index
                while (end < lines.size && lines[end].trimStart().startsWith(">")) end++
                val block = lines.subList(index, end)
                val context = (lines.getOrNull(index - 1).orEmpty() + " " +
                    block.joinToString(" ")).lowercase()
                val exempt = quotesAreQuotedSource ||
                    attributionMarkers.any { it in context }
                if (!exempt) {
                    block.forEach { out += it.trimStart().removePrefix(">").trimStart() }
                }
                index = end
                continue
            }
            out += line
            index++
        }
        return out.joinToString("\n")
    }

    fun unsupportedLimit(
        finalText: String,
        envChecked: Boolean,
        alternateRouteUsed: Boolean,
    ): Boolean {
        val text = ownVoice(finalText).lowercase()
        if (text.isBlank()) return false
        if (provenMarkers.any { it in text }) return false
        val knownFalse = listOf(
            Regex("""screenshot.*(not (visually )?read|unread|saved but)"""),
            Regex("""(cannot|can't|unable).*(test|probe|run).*(as|inside).*(app|uid)"""),
            Regex("""(python|node|pip|gh|git).*(not installed|missing)"""),
            Regex("""(read_file|text reader).*(png|image|screenshot)"""),
            Regex("""(tool|ask_user).*(not available|absent|missing)"""),
            Regex("""only definitive proof|user retest.*definitive"""),
        ).any { it.containsMatchIn(text) }
        if (knownFalse) return !alternateRouteUsed
        if (!limitPatterns.any { it.containsMatchIn(text) }) return false
        return !envChecked && !alternateRouteUsed
    }

    /**
     * T6: root-module claims were prompt-only. A final that names a
     * module version, or claims no modules are installed, without any
     * module.prop / /data/adb/modules read this turn is sent back once:
     * an empty pm path for one manager package proves only that package
     * is absent, and a manager app version is not the module version.
     */
    fun moduleClaimWithoutEvidence(finalText: String, modulePropChecked: Boolean): Boolean {
        if (modulePropChecked) return false
        val text = ownVoice(finalText).lowercase()
        if (text.isBlank()) return false
        if ("module.prop" in text) return false
        val absence = Regex(
            """\b(no|zero|none of the)\b[^.\n]{0,40}\b(root )?modules?\b[^.\n]{0,30}\b(installed|present|found)\b"""
        ).containsMatchIn(text) || Regex(
            """\bmodules?\b[^.\n]{0,20}\b(not installed|absent|missing)\b"""
        ).containsMatchIn(text)
        val versionClaim = Regex(
            """\b(kernelsu|ksud|magisk|lsposed|vector|zygisk|module)\b[^.\n]{0,40}\b(version|v)\s*\d"""
        ).containsMatchIn(text)
        return absence || versionClaim
    }

    fun moduleReprompt(): String =
        "\n\nYour previous draft claims a root-module version or absence without module evidence. " +
            "Do not send it. With root, read /data/adb/modules/*/module.prop for every module " +
            "(id, name, version, versionCode, author, description) and check manager package " +
            "alternatives: an empty pm path for one manager proves only that package is absent, " +
            "ksud version is not the KernelSU driver version, and a module version is not its " +
            "manager app version. Never report a module version not obtained while its " +
            "module.prop is readable; if root cannot read it, say exactly that."

    fun reprompt(): String =
        "\n\nYour previous draft claimed a limit without capability evidence. Do not send it. " +
            "Call env_status first: it is the authoritative self-model and names exact unlocks. " +
            "Then try alternate routes in hierarchy order: direct tool/API/MCP/plugin; files, databases, " +
            "logs, dumpsys, package/UID probes via app/root/Shizuku shell; intents, deep links, providers, " +
            "settings/service commands; accessibility or UI hierarchy; screenshot vision/OCR; coordinate " +
            "UI automation only last. Distinguish not installed, not on PATH, wrong UID, permission denied, " +
            "provider unsupported, and unknown. With root, network probes can run dropped to a target app UID " +
            "with id verification, DNS, TCP/TLS, and owner counters. A saved screenshot must be read with " +
            "read_screen, zoom_chat_image, OCR, or vision. A deferred tool loads with tool_search. " +
            "Only claim a limit after naming the exact check that failed and the unlock."

    private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "svg", "bmp", "heic", "heif", "avif")

    fun isImagePath(path: String): Boolean =
        path.substringBefore('?').substringAfterLast('.', "").lowercase() in imageExtensions

    /**
     * Deterministic image preflight. read_file on an image converts to
     * read_image when vision is available, to view_image_ocr only when
     * OCR intent is explicit, and otherwise blocks with the route.
     * Converted calls are not failed tools.
     */
    enum class ImageRoute { READ_IMAGE, OCR, BLOCKED, NOT_IMAGE }

    fun imageRoute(
        toolName: String,
        path: String?,
        visionAvailable: Boolean,
        ocrIntent: Boolean,
        readImageAvailable: Boolean,
        ocrAvailable: Boolean,
    ): ImageRoute {
        if (toolName != "read_file" || path == null || !isImagePath(path)) return ImageRoute.NOT_IMAGE
        return when {
            ocrIntent && ocrAvailable -> ImageRoute.OCR
            visionAvailable && readImageAvailable -> ImageRoute.READ_IMAGE
            ocrAvailable && !visionAvailable -> ImageRoute.OCR
            else -> ImageRoute.BLOCKED
        }
    }

    fun imageBlockedMessage(path: String): String =
        "Image preflight: $path is an image, so the text reader was not run and this is not a failed tool. " +
            "Attached images are already visible and need no read. For a workspace image call read_image for vision, " +
            "or view_image_ocr only when OCR text is explicitly wanted. Load either with tool_search first if deferred."

    private val safeNextStepTools = setOf(
        "read_image", "view_image_ocr", "read_screen", "zoom_chat_image",
        "env_status", "tool_search", "read_logcat", "browser_read",
        "web_fetch", "github_api", "github_search", "web_search",
    )

    /**
     * Final names an available safe next-step tool but ends the turn
     * instead of executing it. Returns the tool name to execute.
     */
    fun pendingSafeNextStep(finalText: String, availableTools: Set<String>): String? {
        // A quoted next-step mention is not a commitment; stall/limit
        // checks keep the narrow own-voice default.
        val own = ownVoice(finalText, quotesAreQuotedSource = true)
        // Hypothetical or quoted mentions are not commitments.
        if (listOf("if i were to", "hypothetically", "for example, next step", "e.g. next step")
                .any { it in own.lowercase() }) return null
        val text = own.lowercase()
        val nextStep = listOf(
            "next step", "next i", "should read", "need to read", "needs reading",
            "not visually read", "not read yet", "unread", "then read",
            "i will read", "i'll read", "read them with", "inspect them with",
            "fetch the issue", "fetch the full issue", "read the issue",
            "check the issue", "fetch issue", "open the issue",
        ).any { it in text }
        if (!nextStep) return null
        safeNextStepTools.firstOrNull { it in text && it in availableTools }?.let { return it }
        // Safe read-only fetch named by intent, not tool name: a final
        // that defers fetching a full issue or PR runs it this turn.
        val fetchIssue = Regex("(?i)(fetch|read|open|check).{0,40}(full )?(issue|pull request)").containsMatchIn(own)
        if (fetchIssue) {
            return listOf("github_api", "web_fetch", "browser_read")
                .firstOrNull { it in availableTools }
        }
        return null
    }

    fun nextStepReprompt(tool: String): String =
        "\n\nYour previous draft named $tool as the next step and ended the turn without running it. " +
            "Do not send that final. Execute $tool now for the evidence already in this task, then answer from what it shows. " +
            "Only end without it if it is proven unavailable or unsafe, naming the exact check."

    private val uiAutomation = Regex(
        """\binput\s+(tap|swipe|text|keyevent|draganddrop|roll)\b|\bmonkey\b.*-p\b""",
    )

    /** Coordinate UI automation inside a shell command. Screenshot and hierarchy reads are verification, not automation. */
    fun isUiAutomation(toolName: String, argumentsJson: String): Boolean {
        if (toolName !in setOf("shell", "shell_background", "device_owner_shell")) return false
        return uiAutomation.containsMatchIn(argumentsJson.lowercase())
    }

    fun uiAutomationWarning(): String =
        "UI automation is the last resort and was not run yet. Before coordinate taps, swipes, or text input, " +
            "check direct routes in order: 1 direct tool/API/connector/MCP/plugin; 2 files, databases, app data, " +
            "logs, dumpsys, package/UID probes via app/root/Shizuku shell; 3 intents, deep links, content providers, " +
            "settings, service/activity manager commands; 4 accessibility semantic actions or read-only UI hierarchy; " +
            "5 screenshot vision/OCR for verification. Call env_status if capability is uncertain. " +
            "Split read-only discovery from UI automation into separate calls: never bundle vault/file/log " +
            "reads and coordinate taps or swipes in one shell call, because this guard blocks the whole call " +
            "including the read-only part. This block is a steer, not a final answer: execute the recovery " +
            "in this same turn instead of ending on the block. If those routes are checked, proven " +
            "unavailable, or unsafe, state that check, then retry the UI automation in its own call with " +
            "the foreground app verified, bounded steps, stop on app change, and verify the result by " +
            "non-UI evidence where possible."

    /** Route selection fixture: first applicable route wins, UI automation last. */
    enum class Route { DIRECT, DATA, INTENT, ACCESSIBILITY, SCREENSHOT, UI_AUTOMATION }

    fun selectRoute(
        directAvailable: Boolean,
        dataAvailable: Boolean,
        intentAvailable: Boolean,
        accessibilityAvailable: Boolean,
        screenshotNeeded: Boolean,
    ): Route = when {
        directAvailable -> Route.DIRECT
        dataAvailable -> Route.DATA
        intentAvailable -> Route.INTENT
        accessibilityAvailable -> Route.ACCESSIBILITY
        screenshotNeeded -> Route.SCREENSHOT
        else -> Route.UI_AUTOMATION
    }
}
