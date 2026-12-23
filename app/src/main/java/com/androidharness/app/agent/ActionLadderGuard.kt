package com.androidharness.app.agent

/**
 * Explicit action ladder for fix and diagnosis requests.
 *
 * The user asking for a fix is the authorization for a reversible,
 * scoped mitigation: deploy it and verify it in the same turn instead
 * of ending at a second confirmation. Approval stays reserved for
 * install/update, reboot, settings, destructive or irreversible work,
 * and external effects. This guard never loosens tool approval policy:
 * if the harness itself requires an approval card for a call, that card
 * still decides; the model just must not add its own text confirmation
 * gate in front of a reversible scoped step.
 */
internal object ActionLadderGuard {
    enum class MitigationClass { REVERSIBLE_SCOPED, APPROVAL_REQUIRED, UNKNOWN }

    /** Canonical wording shared by the current-turn tail envelope. */
    fun guidance(): String =
        "Action ladder: when the user asked for a fix or diagnosis, that request authorizes " +
            "a reversible, scoped mitigation — deploy it and verify it live in this turn " +
            "without a second confirmation (for example restart your own keeper, component, " +
            "or script; clear your own cache; toggle your own component off and back on; " +
            "re-run a probe), with backup and rollback where state changes. Reserve approval " +
            "for install or update, reboot, settings changes, destructive or irreversible " +
            "actions, and external effects (messaging, spending, publishing, pushing), " +
            "naming the exact risk. A prepared script or a plan left undeployed is not " +
            "closure when a safe reversible verified mitigation exists. This does not " +
            "override the harness approval policy: a required approval card still decides."

    private val noActionMarkers = listOf(
        "report only", "diagnose only", "diagnosis only", "read only", "read-only",
        "do not change", "don't change", "do not fix", "don't fix", "do not deploy",
        "ask me first", "ask first", "wait for my approval", "only tell me",
        "just tell me", "no changes",
    )

    private val fixOrDiagnosis = Regex(
        """\b(fix|repair|resolve|diagnose|diagnosis|investigate|debug|troubleshoot|""" +
            """check why|find out why|figure out why|look into|mitigate|stop it|make it stop)\b"""
    )

    /**
     * True when the newest user request asks for a fix or diagnosis and
     * does not explicitly fence the agent to reporting only. A bare
     * problem report counts: reporting a freeze in a fix-it chat is a
     * request to diagnose and mitigate, not to narrate.
     */
    fun userAuthorizedFixOrDiagnosis(request: String): Boolean {
        val text = request.lowercase().trim()
        if (text.isBlank()) return false
        if (noActionMarkers.any { it in text }) return false
        if (fixOrDiagnosis.containsMatchIn(text)) return true
        return LatestInputGuard.intent(request) == LatestInputGuard.Intent.PROBLEM
    }

    private val approvalRequired = listOf(
        Regex("""\b(install|update|upgrade|flash|reboot|restart (the )?(phone|device)|factory reset)\b"""),
        Regex("""\b(settings|setting|permission|battery exemption|per-app battery|protection)\b"""),
        Regex("""\b(delete|wipe|erase|format|uninstall|clear (app )?data|remove)\b"""),
        Regex("""\b(send|message|email|publish|post|push|merge|spend|pay|purchase|buy)\b"""),
        Regex("""\b(destructive|irreversible|cannot be undone|can't be undone)\b"""),
    )

    private val reversibleScoped = listOf(
        // Restart/relaunch of the agent's own keeper, component, script, daemon.
        Regex("""\b(restart|relaunch|re-?run|start|stop and start)\b[^.\n]{0,60}\b(keeper|component|script|daemon|guard|worker|service)\b"""),
        Regex("""\b(keeper|component|script|daemon|guard)\b[^.\n]{0,40}\b(restart|relaunch)\b"""),
        // Clearing the agent's/app's own cache (never app data: approval class above wins).
        Regex("""\b(clear|flush|reset)\b[^.\n]{0,40}\bcache\b"""),
        // Toggling the agent's own component off/on.
        Regex("""\b(toggle|disable and re-?enable|turn off and (back )?on|off and back on)\b[^.\n]{0,60}\b(component|keeper|guard|worker|module component)\b"""),
        Regex("""\b(component|keeper|guard)\b[^.\n]{0,40}\b(toggle|off and back on)\b"""),
        // Re-running a probe/check is read-only verification.
        Regex("""\b(re-?run|run|repeat)\b[^.\n]{0,40}\b(probe|check|diagnostic|env_status)\b"""),
        // Explicitly reversible + scoped wording.
        Regex("""\breversible\b[^.\n]{0,60}\b(mitigation|fix|step|change)\b"""),
        Regex("""\b(mitigation|fix)\b[^.\n]{0,40}\breversible\b"""),
    )

    /**
     * Classify a described mitigation. Approval-required markers win
     * over reversible ones: "restart the phone" and "clear app data"
     * are never auto-deployed, however reversible they sound.
     */
    fun classify(action: String): MitigationClass {
        val text = action.lowercase()
        if (text.isBlank()) return MitigationClass.UNKNOWN
        if (approvalRequired.any { it.containsMatchIn(text) }) {
            return MitigationClass.APPROVAL_REQUIRED
        }
        if (reversibleScoped.any { it.containsMatchIn(text) }) {
            return MitigationClass.REVERSIBLE_SCOPED
        }
        return MitigationClass.UNKNOWN
    }

    private val deferral = listOf(
        Regex("""\b(should i|shall i|want me to|would you like me to|do you want me to)\b"""),
        Regex("""\b(needs?|requir\w+|waiting for|awaiting)\b[^.\n]{0,40}\b(approval|confirmation|permission|go-ahead)\b"""),
        Regex("""\b(confirm|approve)\b[^.\n]{0,40}\b(before|first|to proceed)\b"""),
        Regex("""\b(prepared|ready to deploy|ready to run|plan is ready)\b"""),
        Regex("""\b(next step|then i (can|will|could))\b[^.\n]{0,30}\b(restart|clear|toggle|re-?run|deploy|run)\b"""),
        Regex("""\b(i can|i could)\b[^.\n]{0,40}\b(restart|clear|toggle|re-?run|deploy)\b"""),
    )

    /**
     * One send-back when a final defers a reversible scoped mitigation
     * behind a second confirmation even though the user already asked
     * for the fix or diagnosis. Approval-class deferrals, report-only
     * requests, and already-deployed work pass.
     */
    fun finalIssue(userRequest: String, finalText: String): String? {
        if (!userAuthorizedFixOrDiagnosis(userRequest)) return null
        val own = SelfAwarenessGuard.ownVoice(finalText)
        if (own.isBlank()) return null
        // Sentence-scoped: the deferral and the reversible action must
        // be in the same sentence, or the action in the sentence right
        // before a bare approval ask ("Restart the keeper. Should I?").
        val sentences = own.split(Regex("""(?<=[.!?])\s+|\n+"""))
            .map { it.trim() }.filter { it.isNotEmpty() }
        for ((index, sentence) in sentences.withIndex()) {
            val lower = sentence.lowercase()
            if (!deferral.any { it.containsMatchIn(lower) }) continue
            val scope = if (index > 0) sentences[index - 1] + " " + sentence else sentence
            if (classify(scope) == MitigationClass.REVERSIBLE_SCOPED) return reprompt()
        }
        return null
    }

    fun reprompt(): String =
        "\n\nYour previous draft stops at a second confirmation for a reversible, scoped " +
            "mitigation. Do not send it. The user already asked for the fix or diagnosis: " +
            "that is the authorization. Deploy the reversible scoped step now (restart your " +
            "own keeper or component, clear your own cache, toggle your own component, or " +
            "re-run the probe), with backup and rollback where state changes, then verify it " +
            "live and report what changed. Reserve approval for install or update, reboot, " +
            "settings, destructive or irreversible actions, and external effects, naming " +
            "the exact risk. A required harness approval card still decides; do not add " +
            "your own text confirmation gate in front of it."
}
