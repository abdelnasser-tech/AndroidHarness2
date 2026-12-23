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
    }

    fun finalReprompt(text: String, state: TurnState, availableTools: Set<String>): String? {
        if (!state.selfUsed && unsupportedLimit(text, state.envChecked, state.alternateRouteUsed)) {
            state.selfUsed = true
            return reprompt()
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
        if (uiCalls.isNotEmpty() && !state.uiWarned && !state.directRouteChecked) {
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
    ) {
        if (calls.any { it.name == "env_status" }) state.envChecked = true
        if (calls.any { it.name in evidenceTools }) state.alternateRouteUsed = true
        if (calls.any {
                it.name in evidenceTools && !isUiAutomation(it.name, it.argumentsJson)
            }) state.directRouteChecked = true
    }


    /** Tools whose use this turn counts as capability or direct-route evidence. */
    val evidenceTools = setOf(
        "env_status", "doctor", "tool_search", "shell", "shell_background",
        "device_owner_shell", "read_file", "list_files", "search_files", "grep",
        "copy_protected_file", "read_logcat", "read_screen", "zoom_chat_image",
        "view_chat_image", "browser_read", "web_fetch", "http_request",
        "app_settings_find", "skills_list", "skill_view",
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
    fun unsupportedLimit(
        finalText: String,
        envChecked: Boolean,
        alternateRouteUsed: Boolean,
    ): Boolean {
        val text = finalText.lowercase()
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
        val text = finalText.lowercase()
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
        val fetchIssue = Regex("(?i)(fetch|read|open|check).{0,40}(full )?(issue|pull request)").containsMatchIn(finalText)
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
            "If those routes are checked, proven unavailable, or unsafe, retry the UI automation with the foreground " +
            "app verified, bounded steps, stop on app change, and verify the result by non-UI evidence where possible."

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
