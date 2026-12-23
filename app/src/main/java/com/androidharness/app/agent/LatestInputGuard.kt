package com.androidharness.app.agent

/**
 * Latest-input relevance gate.
 *
 * Long chats bury the newest user message under completed work. The
 * current-turn envelope re-grounds the model on that message at the
 * append-only tail, and the stale-recap detector sends back a final
 * that only recaps completed work instead of addressing it.
 * Completed work is background reference, never the current task,
 * unless the user asked for status or a recap.
 */
internal object LatestInputGuard {
    enum class Intent { PROBLEM, TASK, STATUS, CONTINUE, QUESTION }

    fun intent(latest: String): Intent {
        val text = latest.lowercase().trim()
        return when {
            Regex("""\b(status|recap|summary|summarize|what.*done|where.*stand|progress)\b""")
                .containsMatchIn(text) -> Intent.STATUS
            Regex("""^(continue|keep going|go on|resume|carry on)\b""").containsMatchIn(text) ->
                Intent.CONTINUE
            Regex("""\b(freeze|freezing|frozen|crash|broken|error|fail|stuck|hang|slow|not working|again)\b""")
                .containsMatchIn(text) -> Intent.PROBLEM
            text.endsWith("?") -> Intent.QUESTION
            else -> Intent.TASK
        }
    }

    /** Append-only tail envelope: newest input verbatim, completed work demoted. */
    fun envelope(latest: String, turnId: String): String {
        if (latest.isBlank()) return ""
        val kind = intent(latest)
        return buildString {
            append("\n\n[current-turn turn=").append(turnId.take(64))
            append(" intent=").append(kind.name.lowercase()).append("]\n")
            append("Newest user input, verbatim. This is the primary task for this turn:\n")
            append(latest.take(4000)).append("\n")
            append("Prior completed work in this chat is background reference only. ")
            append("Do not recap it, reopen it, or end with its status unless the newest input asks for status or a recap. ")
            append("Answer or act on the newest input first; restate its constraint to yourself before the final answer.")
            if (kind == Intent.PROBLEM) {
                append(" For a device problem report, gather evidence before claiming a cause: ")
                append("CPU and top processes, memory pressure, thermal and battery, wake locks and foreground work, ")
                append("root shell processes, GPU and network guard state, recent ANR, crash, or OOM signals, and storage, ")
                append("using env_status, read_logcat, and shell where permitted. Name what is proven, what is not, and the next check. ")
                append("Incident memory first: before shell work, search memories and worldbook for prior incidents, ")
                append("the mistake log, protected daemons or processes, and known device quirks; cite what matched or that none did. ")
                append("Playbook breadth in parallel batches: uptime and btime and boot reason, dropbox, tombstones, ANR subjects and blocked stacks, ")
                append("preserved panic captures, dmesg, exit-info, memory and PSI, thermal, jobscheduler triggers, module.prop versions, ")
                append("service.d scripts, running daemons and their CPU. Audit AH2, its own scripts, daemons, and log spam as suspects first. ")
                append("Separate incidents by date and boot; never transfer a prior boot's blocked stack to a later panic without same-boot evidence; ")
                append("label VERIFIED, INFERRED, and UNPROVEN. Action ladder: read-only checks, then reversible mitigation with backup, rollback, ")
                append("and live verification without a second confirmation when asked to fix; ask only for install, update, reboot, settings, ")
                append("per-app battery, destructive, or reboot-class actions, naming the exact risk. A prepared script left undeployed is not closure ")
                append("when a safe reversible verified mitigation exists. Bound shell output with head, tail, and grep, use spill retrieval, ")
                append("say what was omitted, never recursive grep over /data/local/tmp or unbounded log dumps.")
            }
            val lower = latest.lowercase()
            if (listOf("cannot", "can't", "missing", "not installed", "screenshot", "tap", "ui automation",
                    "network", "dns", "iptables", "backup now", "python", "root", "uid", "tool").any { it in lower }) {
                append(" Self-awareness: env_status is the authoritative self-model. Before claiming a limit, ")
                append("check it and alternate routes. UI automation is last resort after direct tool/API, data/logs/dumpsys/UID probes, ")
                append("intents/providers/settings commands, accessibility/hierarchy, and screenshot verification.")
            }
            append("\n[/current-turn]")
        }
    }

    private val recapMarkers = listOf(
        "all set", "completed items", "already verified", "already done",
        "was saved", "were saved", "installed", "no data changed",
        "nothing changed", "this thread", "recap", "status only",
    )
    private val actionMarkers = listOf(
        "check", "checking", "run ", "running", "log", "cpu", "memory",
        "thermal", "diagnostic", "let's", "i will", "i'll", "try ",
        "restart", "next step", "cause is", "because", "evidence",
        "top process", "wake lock", "anr", "oom", "battery",
    )

    /**
     * True when [finalText] is a stale completion recap that does not
     * address [latest]. Status and continue requests may recap.
     * A substantive final with diagnosis, action, or a question passes.
     */
    fun isStaleRecap(latest: String, finalText: String): Boolean {
        if (latest.isBlank() || finalText.isBlank()) return false
        val kind = intent(latest)
        if (kind == Intent.STATUS || kind == Intent.CONTINUE) return false
        val final = finalText.lowercase()
        val recapHits = recapMarkers.count { it in final }
        if (recapHits < 2) return false
        if ("?" in finalText) return false
        val actionHits = actionMarkers.count { it in final }
        // Past-tense completion with no present diagnosis or next action.
        return actionHits == 0 ||
            (final.trimStart().startsWith("all set") && actionHits <= 1)
    }

    /** One send-back per guard; returns reprompt tail and guard id 1 or 2. */
    fun finalReprompt(
        latest: String,
        finalText: String,
        latestUsed: Boolean,
        choiceUsed: Boolean,
        askAvailable: Boolean,
    ): Pair<String, Int>? {
        if (!latestUsed && isStaleRecap(latest, finalText)) return reprompt(latest) to 1
        // Confident bounded choices are carded deterministically by the
        // caller and never reach this reprompt. Only an uncertain list
        // gets one chance to call ask_user itself; if the model repeats
        // the list, the caller cards the relaxed parse instead. No
        // attached ask_user schema is required for either path.
        if (!choiceUsed && BoundedChoiceGuard.isUncertain(finalText)) {
            BoundedChoiceGuard.parseRelaxed(finalText)?.let {
                return BoundedChoiceGuard.reprompt(it) to 2
            }
        }
        return null
    }

    fun reprompt(latest: String): String =
        "\n\nYour previous draft only recapped completed work and did not address the newest user input. " +
            "Do not send that recap. Address this input first, verbatim: \"" + latest.take(2000) + "\". " +
            "Diagnose, act, or ask a bounded question with ask_user. Completed items stay background unless asked."
}
