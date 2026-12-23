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
 *
 * This guard is text-only and post-hoc: it can send a draft back, it
 * can never grant or execute anything. Destructive framing therefore
 * cannot bypass tool approval, which lives independently in
 * AgentEngine's execute path: ShellPolicy denyReason and exact grant
 * keys with sessionAllowedTools, AppSettingsChangeTool and
 * AppPluginsTool approval previews in every mode, pkg_install /
 * AndroidSdkInstallTool InstallApproval, project-config "ask",
 * plugin-hook PermissionRequest asks, and always-confirmed reminder,
 * alarm, timer, and automation creation.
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

    /**
     * Specific approval-required ACTIONS, not approval-class nouns.
     * "Settings change", "destructive", or "permission" mentioned in
     * passing must not exempt a stall: only a named action that is
     * itself the pending step (install X, reboot, change the battery
     * exemption setting, delete X) earns the approval gate.
     */
    private val specificApprovalAction = listOf(
        Regex("""\b(install|upgrade|flash|reboot|factory reset|uninstall)\b"""),
        Regex("""\bupdate\b[^.\n]{0,40}\b(module|app|package|firmware|system)\b"""),
        Regex("""\b(change|set|grant|revoke|enable|disable)\b[^.\n]{0,50}\b(setting|permission|battery exemption|per-app battery|protection)\b"""),
        Regex("""\b(delete|wipe|erase|format|clear (app )?data)\b"""),
        Regex("""\b(send|publish|post|push|merge|spend|pay|purchase|buy)\b"""),
        Regex("""\brestart (the )?(phone|device)\b"""),
    )

    fun hasSpecificApprovalAction(text: String): Boolean =
        specificApprovalAction.any { it.containsMatchIn(text.lowercase()) }

    /**
     * The pending step named by a stall: the clause after a colon
     * following the deferral/prepared marker ("needs approval: reboot
     * to install..."), else the whole scope. Approval keywords outside
     * that clause do not classify the pending step.
     */
    fun pendingClause(scope: String): String {
        val lower = scope.lowercase()
        val marker = Regex(
            """(needs?|requir\w+|waiting for|awaiting|prepared|ready to deploy|next step)""" +
                """[^:\n]{0,60}:\s*"""
        ).find(lower)
        return if (marker != null) scope.substring(marker.range.last + 1) else scope
    }

    /**
     * Classify the pending step of a stall. A specific approval action
     * in the pending clause wins; generic approval-class words
     * ("settings change", "destructive") never exempt a reversible
     * pending step.
     */
    fun classifyPending(scope: String): MitigationClass {
        val pending = pendingClause(scope)
        if (hasSpecificApprovalAction(pending)) return MitigationClass.APPROVAL_REQUIRED
        if (reversibleScoped.any { it.containsMatchIn(pending.lowercase()) }) {
            return MitigationClass.REVERSIBLE_SCOPED
        }
        return MitigationClass.UNKNOWN
    }

    /** True when a stall's pending step is a specific approval action. */
    fun specificApprovalPending(text: String): Boolean =
        classifyPending(text) == MitigationClass.APPROVAL_REQUIRED

    private val actionObjects = listOf(
        "keeper", "component", "script", "daemon", "guard", "worker",
        "cache", "probe", "diagnostic", "env_status",
    )

    /**
     * Tool-call awareness: true when a reversible step matching the
     * stall's named object already executed successfully this turn.
     * Reprompting then is a false-positive tax (a full extra round).
     */
    fun alreadyExecuted(scope: String, executedActions: List<String>): Boolean {
        if (executedActions.isEmpty()) return false
        val lower = scope.lowercase()
        val objects = actionObjects.filter { it in lower }
        return executedActions.any { action ->
            val a = action.lowercase()
            val reversibleCall = classify(a) == MitigationClass.REVERSIBLE_SCOPED ||
                Regex("""\b(restart|relaunch|clear|flush|toggle|re-?run|run|start|stop)\b""")
                    .containsMatchIn(a)
            reversibleCall && (objects.isEmpty() || objects.any { it in a })
        }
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
    fun finalIssue(
        userRequest: String,
        finalText: String,
        executedActions: List<String> = emptyList(),
        attempt: Int = 1,
    ): String? {
        if (!userAuthorizedFixOrDiagnosis(userRequest)) return null
        val own = SelfAwarenessGuard.ownVoice(finalText)
        if (own.isBlank()) return null
        // Sentence-scoped: the deferral and the reversible action must
        // be in the same sentence, or the action in the sentence right
        // before a bare approval ask ("Restart the keeper. Should I?").
        // The pending step is classified, not any approval keyword in
        // the draft: mentioning a settings change beside a reversible
        // pending step does not exempt the stall.
        val sentences = own.split(Regex("""(?<=[.!?])\s+|\n+"""))
            .map { it.trim() }.filter { it.isNotEmpty() }
        for ((index, sentence) in sentences.withIndex()) {
            val lower = sentence.lowercase()
            if (!deferral.any { it.containsMatchIn(lower) }) continue
            val scope = if (index > 0) sentences[index - 1] + " " + sentence else sentence
            val pending = classifyPending(scope)
            // A prepared step left undeployed with no specific approval
            // action named is a stall even when the step's class is
            // unstated: generic approval words do not exempt it.
            val preparedUnnamed = pending == MitigationClass.UNKNOWN &&
                Regex("""\b(prepared|ready to deploy|ready to run)\b""").containsMatchIn(lower) &&
                Regex("""\b(script|mitigation|fix|step|toggle|config)\b""")
                    .containsMatchIn(scope.lowercase())
            if (pending != MitigationClass.REVERSIBLE_SCOPED && !preparedUnnamed) continue
            if (alreadyExecuted(scope, executedActions)) continue
            return reprompt(attempt)
        }
        return null
    }

    fun reprompt(attempt: Int = 1): String =
        (if (attempt >= 2) {
            "\n\nSecond send-back: your revised draft still stops at a second " +
                "confirmation for a reversible, scoped mitigation. Deploy it now and " +
                "verify live, or name the specific approval-required action that is " +
                "actually the pending step and its exact risk; a generic approval-class " +
                "mention does not exempt the stall."
        } else "") +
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
