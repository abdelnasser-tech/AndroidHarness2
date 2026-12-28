package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolResult

/**
 * Pure, deterministic loop detection for one agent turn. No Android, no IO,
 * no engine state: the caller feeds each completed round in and acts on the
 * verdict. One instance per turn (or call [LoopGuard.reset] between turns).
 * Not thread safe beyond the synchronized [LoopGuard.observeRound].
 *
 * Model: a progress epoch ends whenever the round makes real progress, and
 * loop counters only accumulate inside an epoch.
 *  - Hard progress: a distinct mutating or edit call that succeeded, or a
 *    todo_write whose normalized list actually changed.
 *  - Soft progress: a successful substantive result whose normalized form
 *    was never seen this turn, or polling whose percentage or fraction
 *    moved. This is what exempts legitimate polling and build waits while
 *    their results keep changing.
 * Inside an epoch, exact repeats, fuzzy shell/python/read repeats, A-B-A-B
 * (and A-B-C) cycles, stagnant normalized results, error thrashing,
 * repeated assistant or thinking text, and unchanged todo_write calls each
 * raise a signal. Signals escalate in a bounded sequence per epoch:
 * STEER, then ANSWER_ONLY, then STOP. Progress resets the sequence.
 * Tool calls after ANSWER_ONLY (other than a final todo_write) go straight
 * to STOP, so the guard cannot be argued with indefinitely.
 */
enum class LoopGuardStage { NONE, STEER, ANSWER_ONLY, STOP }

enum class LoopGuardReason {
    NONE,
    EXACT_REPEAT,
    FUZZY_REPEAT,
    CYCLE,
    RESULT_STAGNATION,
    ERROR_THRASHING,
    TEXT_REPETITION,
    THINKING_REPETITION,
    TODO_NO_PROGRESS,
    POLLING_STAGNATION,
    SLEEP_POLLING,
    TIMEOUT_REPEAT,
    NO_PROGRESS_ROUNDS,
    USELESS_REPEAT,
    TOOL_DISCOVERY,
    ANSWER_ONLY_IGNORED,
    QUESTION_AUTO_CONTINUE,
    HYPOTHESIS_THRASH,
}

data class LoopGuardVerdict(
    val stage: LoopGuardStage,
    val reason: LoopGuardReason,
    /** Guidance to inject or show. Empty when [stage] is NONE. */
    val note: String,
    /** Progress epoch this verdict belongs to; increments on progress. */
    val epoch: Int,
    /** Signals raised inside the current epoch, including this one. */
    val strikes: Int,
    val blockTodoWrite: Boolean = false,
)

data class LoopGuardConfig(
    val exactRepeatThreshold: Int = 3,
    val fuzzyRepeatThreshold: Int = 3,
    val resultStagnationThreshold: Int = 3,
    val sameErrorThreshold: Int = 3,
    val errorRoundsThreshold: Int = 4,
    val textRepeatThreshold: Int = 3,
    val todoSameThreshold: Int = 3,
    /** Unchanged polling rounds tolerated before steering. Changing
     *  polling results are progress and never reach this. */
    val pollingStagnationThreshold: Int = 8,
    /** Tool rounds without hard progress (a distinct mutation or a todo
     *  change) before steering, however varied the reads are. Signals
     *  repeat every [noProgressGraceRounds] rounds after that. */
    val noProgressRoundThreshold: Int = 40,
    val noProgressGraceRounds: Int = 10,
    /** Rounds containing a shell sleep, or cumulative slept seconds,
     *  without hard progress before steering. */
    val sleepRoundThreshold: Int = 3,
    val sleepSecondsThreshold: Int = 120,
    /** Timed-out tool results in one epoch before steering. Each timeout
     *  already burned its full budget, so this is lower than error thrash. */
    val timeoutRepeatThreshold: Int = 2,
    /** Identical successful-but-useless calls (empty/short/no-result
     *  output, or a dedupe pointer) since the last hard progress before
     *  steering. Two already prove no progress: nothing mutated between
     *  them, so waiting for a third only re-bills the same nothing.
     *  Soft progress from other calls does not reset this count. */
    val uselessRepeatThreshold: Int = 2,
    val fuzzySimilarity: Double = 0.85,
    val textSimilarity: Double = 0.90,
) {
    init {
        require(exactRepeatThreshold >= 2) { "exactRepeatThreshold must be at least 2" }
        require(fuzzyRepeatThreshold >= 2) { "fuzzyRepeatThreshold must be at least 2" }
        require(resultStagnationThreshold >= 2) { "resultStagnationThreshold must be at least 2" }
        require(sameErrorThreshold >= 2) { "sameErrorThreshold must be at least 2" }
        require(errorRoundsThreshold >= 2) { "errorRoundsThreshold must be at least 2" }
        require(textRepeatThreshold >= 2) { "textRepeatThreshold must be at least 2" }
        require(todoSameThreshold >= 2) { "todoSameThreshold must be at least 2" }
        require(pollingStagnationThreshold >= 2) { "pollingStagnationThreshold must be at least 2" }
        require(noProgressRoundThreshold >= 2) { "noProgressRoundThreshold must be at least 2" }
        require(noProgressGraceRounds >= 1) { "noProgressGraceRounds must be at least 1" }
        require(sleepRoundThreshold >= 2) { "sleepRoundThreshold must be at least 2" }
        require(sleepSecondsThreshold >= 1) { "sleepSecondsThreshold must be at least 1" }
        require(timeoutRepeatThreshold >= 2) { "timeoutRepeatThreshold must be at least 2" }
        require(uselessRepeatThreshold >= 2) { "uselessRepeatThreshold must be at least 2" }
        require(fuzzySimilarity in 0.0..1.0) { "fuzzySimilarity must be in 0..1" }
        require(textSimilarity in 0.0..1.0) { "textSimilarity must be in 0..1" }
    }
}

class LoopGuard(private val config: LoopGuardConfig = LoopGuardConfig()) {

    private data class CallEntry(
        val name: String,
        val exactSig: String,
        val cycleSig: String,
        val fuzzyKey: String?,
        val fuzzySig: String?,
        val fuzzyTokens: Set<String>,
        val ok: Boolean?,
        val resultFp: String?,
        val errorFp: String?,
        val polling: Boolean,
        /** Blocking bg_list wait: exempt from stagnation, never a poll strike. */
        val bgWait: Boolean = false,
        val todoFp: String?,
        val mutationCandidate: Boolean,
        val distinctMutation: Boolean,
        val todoChanged: Boolean,
        val progressResult: Boolean,
        val sleepSeconds: Int = 0,
        val timedOut: Boolean = false,
        /** Exact tool a discovery/schema error named, if any. */
        val discoveryHint: String? = null,
        /** Succeeded but carried nothing usable: empty/short/generic or
         *  no-result output, or a dedupe pointer to an earlier result. */
        val uselessSuccess: Boolean = false,
        /** Deterministic loop-breaker refusal: the model retried a call
         *  already blocked twice. Escalation wording changes per attempt,
         *  so result/error fingerprints cannot track it. */
        val loopBreakerRefusal: Boolean = false,
        /** ask_user nobody answered: the app continued with the model's
         *  own recommendation. Not user input and not progress. */
        val autoAnsweredAsk: Boolean = false,
    )

    private data class TextEntry(val fingerprint: String, val tokens: Set<String>)

    private data class Signal(val reason: LoopGuardReason, val detail: String)

    private var epoch = 0
    private var strikes = 0
    private var stage = LoopGuardStage.NONE
    private var lastReason = LoopGuardReason.NONE
    private var errorRoundsInEpoch = 0
    private var discoveryRoundsInEpoch = 0
    private var discoverySteeredInEpoch = false
    private var pollStagnantRounds = 0
    private var lastTodoFp: String? = null
    private var lastPollNumberSig: String? = null
    private var consecutiveTodoOnlyRounds = 0
    private var roundsSinceHardProgress = 0
    private var sleepRoundsSinceHardProgress = 0
    private var sleepSecondsSinceHardProgress = 0
    private var timeoutsSinceHardProgress = 0

    private val epochCalls = mutableListOf<CallEntry>()
    private val cycleHistory = mutableListOf<CallEntry>()
    private val epochTexts = mutableListOf<TextEntry>()
    private val epochThinking = mutableListOf<TextEntry>()
    private val seenResultFps = LinkedHashSet<String>()
    private val seenMutationSigs = LinkedHashSet<String>()
    /** Useless-success counts by exact signature. Survives soft-progress
     *  epochs (varied reads between repeats must not launder them);
     *  cleared only by hard progress, when a re-check is legitimate. */
    private val uselessCounts = LinkedHashMap<String, Int>()
    /** Loop-breaker refusals by exact signature. Like [uselessCounts],
     *  survives soft progress and todo flips; cleared only by a distinct
     *  mutation, when state actually changed. */
    private val breakerCounts = LinkedHashMap<String, Int>()
    /** Auto-answered ask_user rounds since the last distinct mutation.
     *  Survives soft progress and todo flips like [uselessCounts]: a
     *  varied read between two unanswered questions does not turn the
     *  second silence into a decision. */
    private var autoAnsweredAsks = 0

    /**
     * Hypothesis-thrash state, deliberately outside progress epochs:
     * an edit is hard progress and a verify round with new DOM/pixel
     * data is soft progress, so epoch counters reset every cycle and
     * 50+ rounds of local hypothesis iteration never steered (the
     * Obsidian embed-caption incident). Keyed by normalized target
     * path, never raw error strings, so shifting line numbers or
     * DOM/pixel offsets cannot fork or reset the counter. Only a
     * verified fix or completed research clears a key; new
     * diagnostic data alone does not.
     */
    private data class ThrashState(
        var edits: Int = 0,
        var failedHypotheses: Int = 0,
        var steered: Boolean = false,
        var researchSearch: Boolean = false,
        var researchFetch: Boolean = false,
        var awaitingVerify: Boolean = false,
        var thirdParty: Boolean = false,
        var lastEditSignature: String? = null,
    )
    private val thrashByTarget = LinkedHashMap<String, ThrashState>()
    /** Keys whose research steer already fired and research completed
     *  (or no source was found): never re-steer the same key in the
     *  same turn, so the gate cannot loop. */
    private val thrashCompleted = LinkedHashSet<String>()
    private var lastEditTarget: String? = null
    /** Research steers fired this turn; the final report names it. */
    var hypothesisSteerCount: Int = 0
        private set
    /** Steered keys whose research completed this turn. */
    val hypothesisResearchCompletedCount: Int
        get() = thrashCompleted.size

    fun reset() {
        synchronized(this) {
            epoch = 0
            strikes = 0
            stage = LoopGuardStage.NONE
            lastReason = LoopGuardReason.NONE
            errorRoundsInEpoch = 0
            discoveryRoundsInEpoch = 0
            discoverySteeredInEpoch = false
            pollStagnantRounds = 0
            lastTodoFp = null
            lastPollNumberSig = null
            consecutiveTodoOnlyRounds = 0
            roundsSinceHardProgress = 0
            sleepRoundsSinceHardProgress = 0
            sleepSecondsSinceHardProgress = 0
            timeoutsSinceHardProgress = 0
            epochCalls.clear()
            cycleHistory.clear()
            epochTexts.clear()
            epochThinking.clear()
            seenResultFps.clear()
            seenMutationSigs.clear()
            uselessCounts.clear()
            breakerCounts.clear()
            autoAnsweredAsks = 0
            thrashByTarget.clear()
            thrashCompleted.clear()
            lastEditTarget = null
            hypothesisSteerCount = 0
        }
    }

    /**
     * Observe one completed model round.
     *
     * @param text assistant visible text for the round, may be blank.
     * @param thinking assistant thinking text for the round, may be blank.
     * @param calls tool calls the round made, in order.
     * @param results tool results keyed by [ToolCallData.id]. Calls with
     *   no result yet are treated as attempted, never as progress.
     * @param readOnlyNames tool names the caller knows are read-only, for
     *   example from the registry. Unknown tools not listed here and not
     *   matching a known read pattern count as mutation candidates, so
     *   passing this keeps MCP and plugin reads from looking like edits.
     * @return the action for this round. Stage NONE means continue. A
     *   non-NONE stage is raised once per signal; strikes persist inside
     *   the epoch even if an intervening round raises no new signal.
     */
    @Synchronized
    fun observeRound(
        text: String = "",
        thinking: String = "",
        calls: List<ToolCallData> = emptyList(),
        results: Map<String, ToolResult> = emptyMap(),
        readOnlyNames: Set<String>? = null,
    ): LoopGuardVerdict {
        val infos = calls.map { analyze(it, results[it.id], readOnlyNames) }
        val hardProgress = infos.any { it.distinctMutation || it.todoChanged }
        val softProgress = infos.any { it.progressResult }
        val progress = hardProgress || softProgress

        // Record what this round proved, whatever the verdict, so the next
        // round is judged against it.
        infos.forEach { info ->
            if (info.ok == true && info.resultFp != null) addBounded(seenResultFps, info.resultFp)
            if (info.ok == true && info.mutationCandidate) addBounded(seenMutationSigs, info.exactSig)
            if (info.ok == true && info.todoFp != null) lastTodoFp = info.todoFp
        }
        pollNumberSig(calls, results)?.let { lastPollNumberSig = it }

        val defiedAnswerOnly = stage == LoopGuardStage.ANSWER_ONLY &&
            calls.any { it.name != "todo_write" }
        if (defiedAnswerOnly) {
            appendRound(infos, text, thinking)
            strikes += 1
            stage = LoopGuardStage.STOP
            lastReason = LoopGuardReason.ANSWER_ONLY_IGNORED
            return verdict(
                LoopGuardStage.STOP,
                LoopGuardReason.ANSWER_ONLY_IGNORED,
                "Tool calls continued after the answer-only instruction",
            )
        }

        // Hypothesis thrash is judged before progress handling: edits
        // and fresh verify data are progress, and that is exactly what
        // laundered local iteration. The steer consumes no strike and
        // never escalates, so the research calls it asks for can run.
        thrashSignal(calls, results)?.let { signal ->
            appendRound(infos, text, thinking)
            hypothesisSteerCount += 1
            stage = LoopGuardStage.STEER
            lastReason = LoopGuardReason.HYPOTHESIS_THRASH
            return verdict(LoopGuardStage.STEER, LoopGuardReason.HYPOTHESIS_THRASH, signal)
        }

        if (infos.isNotEmpty()) {
            if (hardProgress) {
                roundsSinceHardProgress = 0
                sleepRoundsSinceHardProgress = 0
                sleepSecondsSinceHardProgress = 0
                timeoutsSinceHardProgress = 0
            } else {
                roundsSinceHardProgress += 1
                val slept = infos.sumOf { it.sleepSeconds }
                if (slept > 0) {
                    sleepRoundsSinceHardProgress += 1
                    sleepSecondsSinceHardProgress += slept
                }
                timeoutsSinceHardProgress += infos.count { it.timedOut }
            }
        }
        val guardSignalDue = !hardProgress && infos.isNotEmpty() && (
            timeoutsSinceHardProgress >= config.timeoutRepeatThreshold ||
            sleepRoundsSinceHardProgress >= config.sleepRoundThreshold ||
            sleepSecondsSinceHardProgress >= config.sleepSecondsThreshold ||
            (roundsSinceHardProgress >= config.noProgressRoundThreshold &&
                (roundsSinceHardProgress - config.noProgressRoundThreshold) % config.noProgressGraceRounds == 0)
            )
        // Identical successful-but-useless calls: counted across
        // soft-progress epochs, because a varied read between repeats
        // does not make the repeat useful. Hard progress clears the
        // counts (state changed; a re-check is legitimate) and a round
        // containing it is never itself counted.
        // A todo flip is bookkeeping, not state change: it must not
        // launder useless repeats or ignored breakers (device turn:
        // todo_write interleaved with identical file_info retries).
        val distinctMutation = infos.any { it.distinctMutation }
        if (distinctMutation) {
            uselessCounts.clear()
            breakerCounts.clear()
            autoAnsweredAsks = 0
        } else {
            // Repeated silence is not a decision loop the model may run
            // on its own: the second auto-answered question with no
            // distinct mutation since the first steers, the third goes
            // answer-only, and any further tool call (ask_user included)
            // defies that into STOP above. One auto-continue in an
            // otherwise progressing turn stays free.
            val autoAsks = infos.count { it.autoAnsweredAsk }
            if (autoAsks > 0) {
                autoAnsweredAsks += autoAsks
                if (autoAnsweredAsks >= 2) {
                    appendRound(infos, text, thinking)
                    strikes += 1
                    stage = when (strikes) {
                        1 -> LoopGuardStage.STEER
                        2 -> LoopGuardStage.ANSWER_ONLY
                        else -> LoopGuardStage.STOP
                    }
                    lastReason = LoopGuardReason.QUESTION_AUTO_CONTINUE
                    return verdict(
                        stage,
                        LoopGuardReason.QUESTION_AUTO_CONTINUE,
                        "$autoAnsweredAsks questions auto-continued unanswered with no change made between them",
                    )
                }
            }
            var breakerWorst: CallEntry? = null
            var breakerWorstCount = 0
            for (info in infos) {
                if (!info.loopBreakerRefusal) continue
                val count = (breakerCounts[info.exactSig] ?: 0) + 1
                breakerCounts[info.exactSig] = count
                while (breakerCounts.size > MAX_SEEN) {
                    val it = breakerCounts.iterator()
                    it.next()
                    it.remove()
                }
                if (count > breakerWorstCount) {
                    breakerWorst = info
                    breakerWorstCount = count
                }
            }
            if (breakerWorst != null && breakerWorstCount >= 2) {
                appendRound(infos, text, thinking)
                strikes += 1
                stage = when (strikes) {
                    1 -> LoopGuardStage.STEER
                    2 -> LoopGuardStage.ANSWER_ONLY
                    else -> LoopGuardStage.STOP
                }
                lastReason = LoopGuardReason.ERROR_THRASHING
                return verdict(
                    stage,
                    LoopGuardReason.ERROR_THRASHING,
                    "The loop breaker blocked the same ${breakerWorst.name} call " +
                        "$breakerWorstCount times and it was retried unchanged anyway",
                )
            }
            var worst: CallEntry? = null
            var worstCount = 0
            for (info in infos) {
                if (!info.uselessSuccess) continue
                val count = (uselessCounts[info.exactSig] ?: 0) + 1
                uselessCounts[info.exactSig] = count
                while (uselessCounts.size > MAX_SEEN) {
                    val it = uselessCounts.iterator()
                    it.next()
                    it.remove()
                }
                if (count > worstCount) {
                    worst = info
                    worstCount = count
                }
            }
            if (worst != null && worstCount >= config.uselessRepeatThreshold) {
                appendRound(infos, text, thinking)
                strikes += 1
                stage = when (strikes) {
                    1 -> LoopGuardStage.STEER
                    2 -> LoopGuardStage.ANSWER_ONLY
                    else -> LoopGuardStage.STOP
                }
                lastReason = LoopGuardReason.USELESS_REPEAT
                return verdict(
                    stage,
                    LoopGuardReason.USELESS_REPEAT,
                    "The same ${worst.name} call succeeded $worstCount times with " +
                        "empty or no-result output and nothing changed in between",
                )
            }
        }
        if (progress && !guardSignalDue) {
            epoch += 1
            // Soft progress below the no-progress threshold clears strikes;
            // at or past it, strikes persist so escalation is not reset by
            // one more varied read.
            if (hardProgress || roundsSinceHardProgress < config.noProgressRoundThreshold) {
                strikes = 0
                stage = LoopGuardStage.NONE
                lastReason = LoopGuardReason.NONE
            }
            epochCalls.clear()
            epochTexts.clear()
            epochThinking.clear()
            if (hardProgress) cycleHistory.clear()
            errorRoundsInEpoch = if (infos.any { it.errorFp != null }) 1 else 0
            discoveryRoundsInEpoch = if (infos.any { it.discoveryHint != null }) 1 else 0
            if (infos.none { it.discoveryHint != null }) discoverySteeredInEpoch = false
            pollStagnantRounds = if (infos.isNotEmpty() && infos.all { it.polling && !it.bgWait }) 1 else 0
            consecutiveTodoOnlyRounds = if (infos.isNotEmpty() && infos.all { it.name == "todo_write" }) 1 else 0
            appendRound(infos, text, thinking)
            return LoopGuardVerdict(LoopGuardStage.NONE, LoopGuardReason.NONE, "", epoch, strikes)
        }

        appendRound(infos, text, thinking)
        consecutiveTodoOnlyRounds = when {
            infos.isEmpty() || infos.any { it.name != "todo_write" } -> 0
            infos.any { it.todoChanged } -> 1
            else -> consecutiveTodoOnlyRounds + 1
        }
        if (infos.any { it.errorFp != null }) errorRoundsInEpoch += 1
        if (infos.any { it.discoveryHint != null }) discoveryRoundsInEpoch += 1
        when {
            infos.isNotEmpty() && infos.all { it.polling && !it.bgWait } && infos.all { it.ok == true } ->
                pollStagnantRounds += 1
            infos.any { !it.polling } -> pollStagnantRounds = 0
        }

        val signal = detect(infos, text, thinking)
            ?: return LoopGuardVerdict(LoopGuardStage.NONE, LoopGuardReason.NONE, "", epoch, strikes)
        if (signal.reason == LoopGuardReason.TOOL_DISCOVERY) {
            // Discovery/schema errors steer once with the exact tool name
            // and never escalate: a corrected different call must always
            // be allowed to run. No strike is consumed.
            discoverySteeredInEpoch = true
            stage = LoopGuardStage.STEER
            lastReason = signal.reason
            return verdict(LoopGuardStage.STEER, signal.reason, signal.detail)
        }
        strikes += 1
        stage = when (strikes) {
            1 -> LoopGuardStage.STEER
            2 -> LoopGuardStage.ANSWER_ONLY
            else -> LoopGuardStage.STOP
        }
        lastReason = signal.reason
        return verdict(stage, signal.reason, signal.detail)
    }

    private fun verdict(stage: LoopGuardStage, reason: LoopGuardReason, detail: String): LoopGuardVerdict {
        val note = when {
            stage == LoopGuardStage.STEER && reason == LoopGuardReason.HYPOTHESIS_THRASH ->
                "[Research escalation] $detail. Stop local iteration and research before " +
                    "the next edit: run web_search and web_fetch for known solutions first " +
                    "(official docs, GitHub issues, forum threads for the exact third-party " +
                    "behavior), read at least one real source page, then state which source " +
                    "supports the next hypothesis or plainly say no source found. The next " +
                    "edit must cite that source or the no-source finding. Carve-out: purely " +
                    "local deterministic bugs (SyntaxError, NameError, AttributeError on None " +
                    "in a one-off script) are exempt; this steer is for real API/platform " +
                    "unknowns. State in your final report that this research steer fired."
            stage == LoopGuardStage.NONE -> ""
            stage == LoopGuardStage.STEER -> "[Loop guard] $detail with no progress since the last " +
                "change or new result. " + steerAdvice(reason)
            stage == LoopGuardStage.ANSWER_ONLY -> "[Loop guard] $detail again after a steer. " +
                "No more tool calls this turn except a final todo_write to close the task list silently. " +
                "Give the substantive final answer now from evidence already gathered, leading with the outcome, " +
                "findings, changes, and verification, and name any blocker plainly. Task list status is at most " +
                "one short trailing line; never answer with status only."
            else -> "[Loop guard] $detail. Stop this turn instead of " +
                "looping. Summarize what is done, what is blocked, and the next step."
        }
        return LoopGuardVerdict(stage, reason, note, epoch, strikes,
            blockTodoWrite = stage == LoopGuardStage.STEER && reason == LoopGuardReason.TODO_NO_PROGRESS)
    }

    private fun steerAdvice(reason: LoopGuardReason): String = when (reason) {
        LoopGuardReason.ERROR_THRASHING ->
            "Do not retry the same failing approach. Read the error, fix its cause, " +
                "or answer and name the blocker."
        LoopGuardReason.TOOL_DISCOVERY ->
            "Stop guessing tool names. Call the exact tool named above, loading it " +
                "with tool_search query \"select:<name>\" first if it is deferred, " +
                "or check env_status before claiming a capability is missing."
        LoopGuardReason.POLLING_STAGNATION, LoopGuardReason.SLEEP_POLLING ->
            "Stop sleep-polling. Run long work with shell_background and wait once with " +
                "bg_list wait_seconds (id optional), or report the " +
                "current status and what is still running. Never force-stop the app " +
                "being tested just to end a poll."
        LoopGuardReason.TIMEOUT_REPEAT ->
            "Do not retry a timed-out command unchanged. Shrink its scope, add " +
                "progress output, split it, or run it in the background."
        LoopGuardReason.NO_PROGRESS_ROUNDS ->
            "Checkpoint now: update the todo list with what is proven, make the " +
                "next change, or give the substantive answer with the blocker."
        LoopGuardReason.USELESS_REPEAT ->
            "It succeeded but returned nothing usable, and repeating it unchanged " +
                "cannot change that. Change the inputs, verify the target exists " +
                "first, try a different tool, or answer and name the blocker."
        LoopGuardReason.TODO_NO_PROGRESS ->
            "Only write the todo list when a status actually changes. Do the next " +
                "task, or answer and name the blocker."
        LoopGuardReason.QUESTION_AUTO_CONTINUE ->
            "Nobody is answering: stop asking and either do the reversible " +
                "work you already have a recommendation for, or give the final " +
                "answer naming the decision that is waiting."
        LoopGuardReason.TEXT_REPETITION, LoopGuardReason.THINKING_REPETITION ->
            "Do not restate the same plan. Take a materially different next step, " +
                "or answer with what you have."
        else ->
            "Do not repeat it. Use the result already in context, try a materially " +
                "different approach, or answer and name the blocker."
    }

    /**
     * Hypothesis-thrash detector. Returns steer detail when a target
     * crosses the threshold this round, else null. Thresholds: 2
     * failed hypotheses (edit applied, verification still failing) or
     * 3 edits to the same target without a verified fix; unfamiliar
     * third-party targets steer after the first failed hypothesis,
     * before the second edit. One steer per key per turn.
     */
    private fun thrashSignal(
        calls: List<ToolCallData>,
        results: Map<String, ToolResult>,
    ): String? {
        var signal: String? = null
        for (call in calls) {
            val result = results[call.id]
            val args = parseArgs(call.argumentsJson)
            // Research completion is scoped to one steered key (the
            // oldest incomplete), never all keys at once, and only a
            // successful result counts: a failed fetch proves nothing
            // was read. Two steered targets need two research rounds.
            if (result?.ok == true) {
                val scoped = thrashByTarget.values.firstOrNull { it.steered }
                when (call.name) {
                    "web_search" -> scoped?.researchSearch = true
                    "web_fetch", "browser_read" -> scoped?.researchFetch = true
                }
            }
            // Research done (search plus at least one fetched source
            // page, usable or not): accept the source-backed change or
            // the explicit no-source finding and never re-steer this
            // key in this turn.
            val researched = thrashByTarget.entries
                .filter { it.value.steered && it.value.researchSearch && it.value.researchFetch }
                .map { it.key }
            for (key in researched) {
                thrashByTarget.remove(key)
                thrashCompleted += key
                if (lastEditTarget == key) lastEditTarget = null
            }

            val editTarget = editTargetOf(call, args)
            if (editTarget != null) {
                if (result?.ok == false) continue
                val key = normalizeThrashKey(editTarget)
                if (key in thrashCompleted) continue
                val state = thrashByTarget.getOrPut(key) { ThrashState() }
                while (thrashByTarget.size > MAX_SEEN) {
                    val it = thrashByTarget.iterator(); it.next(); it.remove()
                }
                // An identical repeat edit is exact-repeat territory,
                // not a new hypothesis.
                val signature = call.name + ":" + call.argumentsJson
                if (signature == state.lastEditSignature) continue
                state.lastEditSignature = signature
                state.edits += 1
                state.awaitingVerify = true
                if (isThirdPartyTarget(key)) state.thirdParty = true
                lastEditTarget = key
                if (!state.steered && state.edits >= THRASH_EDIT_THRESHOLD) {
                    state.steered = true
                    signal = signal ?: "${state.edits} edits to $key without a verified fix"
                }
                continue
            }

            // Verification of the most recent edit: any substantive
            // non-edit, non-research, non-todo call while a fix is
            // awaiting verification. New diagnostic data alone clears
            // nothing; only the outcomes below move the counter.
            val key = lastEditTarget ?: continue
            val state = thrashByTarget[key] ?: continue
            if (!state.awaitingVerify) continue
            if (call.name in setOf("todo_write", "ask_user", "web_search", "web_fetch")) continue
            val output = result?.output.orEmpty()
            val command = stringArg(args, "command", "cmd", "script").orEmpty()
            state.awaitingVerify = false
            when {
                isTrivialLocalBug(key, command, output) -> {
                    // Local deterministic typo class: this hypothesis
                    // does not count toward thrash at all.
                    state.edits = maxOf(0, state.edits - 1)
                }
                result?.ok == true && VERIFY_SUCCESS.containsMatchIn(output) -> {
                    // Verified fix clears the key outright.
                    thrashByTarget.remove(key)
                    if (lastEditTarget == key) lastEditTarget = null
                }
                result?.ok == false || VERIFY_FAILURE.containsMatchIn(output) -> {
                    state.failedHypotheses += 1
                    val threshold = if (state.thirdParty) 1 else THRASH_FAILED_THRESHOLD
                    if (!state.steered && state.failedHypotheses >= threshold) {
                        state.steered = true
                        signal = signal ?: "${state.failedHypotheses} failed " +
                            "hypotheses on $key (edit applied, verification still failing)"
                    }
                }
                else -> {
                    // Neutral diagnostic round: strikes stand.
                }
            }
        }
        return signal
    }

    /** Normalized target/symptom key: path only, offsets stripped. */
    private fun normalizeThrashKey(target: String): String {
        var key = target.trim().trim('"', '\'').replace('\\', '/').lowercase()
        key = key.substringBefore('#')
        key = key.replace(Regex(":\\d+(:\\d+)?$"), "")
        key = key.replace(Regex("/{2,}"), "/")
        while (key.startsWith("./")) key = key.removePrefix("./")
        if (key.length > 1) key = key.removeSuffix("/")
        return key
    }

    private fun editTargetOf(call: ToolCallData, args: Map<String, Any?>): String? {
        if (call.name in EDIT_TOOLS) {
            return stringArg(args, "path", "file_path", "filepath", "file", "destination", "target")
        }
        if (call.name in SHELL_TOOLS) {
            val command = stringArg(args, "command", "cmd", "script") ?: return null
            // sed -i ... file / tee file / cp|mv src dst / > file
            Regex("""\bsed\s+(?:-\S+\s+)*-i\S*\s+(?:'[^']*'|"[^"]*"|\S+)\s+(\S+)""")
                .find(command)?.let { return it.groupValues[1] }
            Regex("""\btee\s+(?:-\S+\s+)*(\S+)""").find(command)?.let { return it.groupValues[1] }
            Regex("""\b(?:cp|mv)\s+(?:-\S+\s+)*\S+\s+(\S+)""")
                .find(command)?.let { return it.groupValues[1] }
            Regex("""(?<!\d)>\s*([^\s;|&]+)""").find(command)?.let {
                val target = it.groupValues[1]
                if (target != "/dev/null") return target
            }
        }
        return null
    }

    private fun isThirdPartyTarget(key: String): Boolean =
        // Target path only: mentioning obsidian/snippet in edit
        // content of an unrelated file must not trigger 1-fail.
        THIRD_PARTY_MARKERS.any { it in key }

    private fun isTrivialLocalBug(key: String, command: String, output: String): Boolean {
        if (!TRIVIAL_LOCAL_ERROR.containsMatchIn(output)) return false
        return key.endsWith(".py") || "python" in command.lowercase() ||
            key.substringAfterLast('/').contains("script")
    }

    private fun appendRound(infos: List<CallEntry>, text: String, thinking: String) {
        epochCalls += infos
        trim(epochCalls, MAX_EPOCH_CALLS)
        cycleHistory += infos
        trim(cycleHistory, MAX_CYCLE_HISTORY)
        textEntry(text)?.let { epochTexts += it; trim(epochTexts, MAX_TEXT_ENTRIES) }
        textEntry(thinking)?.let { epochThinking += it; trim(epochThinking, MAX_TEXT_ENTRIES) }
    }

    private fun <T> trim(list: MutableList<T>, max: Int) {
        while (list.size > max) list.removeAt(0)
    }

    private fun addBounded(set: LinkedHashSet<String>, value: String) {
        set += value
        while (set.size > MAX_SEEN) {
            val it = set.iterator()
            it.next()
            it.remove()
        }
    }

    // -- Detection ----------------------------------------------------------

    private fun detect(infos: List<CallEntry>, text: String, thinking: String): Signal? {
        if (consecutiveTodoOnlyRounds >= 2 && infos.isNotEmpty() &&
            infos.all { it.name == "todo_write" } && infos.none { it.todoChanged }) return Signal(
            LoopGuardReason.TODO_NO_PROGRESS,
            "todo_write was the only call for $consecutiveTodoOnlyRounds consecutive rounds with no state change; todo_write is removed next round, do substantive work or give the final answer",
        )
        // Exact screenshot pattern: unchanged todo list plus repeated
        // read-only shell/read target plus repeated assistant text is one
        // composite cycle. Block on the second cycle, not the third.
        val todoRepeated = epochCalls.mapNotNull { it.todoFp }.groupingBy { it }.eachCount()
            .values.any { it >= 2 }
        val readRepeated = epochCalls.filter { it.name != "todo_write" }.any { info ->
            epochCalls.count { other ->
                other.name != "todo_write" && (other.exactSig == info.exactSig ||
                    (info.fuzzyKey != null && other.fuzzyKey == info.fuzzyKey &&
                        (other.fuzzySig == info.fuzzySig ||
                            jaccard(other.fuzzyTokens, info.fuzzyTokens) >= config.fuzzySimilarity ||
                            tokenSubset(other.fuzzyTokens, info.fuzzyTokens))))
            } >= 2
        }
        val textRepeated = epochTexts.any { entry ->
            epochTexts.count { other -> other.fingerprint == entry.fingerprint ||
                jaccard(other.tokens, entry.tokens) >= config.textSimilarity } >= 2
        }
        if (todoRepeated && readRepeated && textRepeated) return Signal(
            LoopGuardReason.CYCLE,
            "Unchanged todo list, repeated read-only target, and repeated assistant text cycled twice",
        )
        if (timeoutsSinceHardProgress >= config.timeoutRepeatThreshold &&
            infos.any { it.timedOut }) return Signal(
            LoopGuardReason.TIMEOUT_REPEAT,
            "Tool calls timed out $timeoutsSinceHardProgress times with no hard progress between them",
        )
        if ((sleepRoundsSinceHardProgress >= config.sleepRoundThreshold ||
                sleepSecondsSinceHardProgress >= config.sleepSecondsThreshold) &&
            infos.any { it.sleepSeconds > 0 }) return Signal(
            LoopGuardReason.SLEEP_POLLING,
            "Shell sleep-polling ran $sleepRoundsSinceHardProgress rounds " +
                "(${sleepSecondsSinceHardProgress}s slept) with no hard progress",
        )
        if (roundsSinceHardProgress >= config.noProgressRoundThreshold &&
            (roundsSinceHardProgress - config.noProgressRoundThreshold) % config.noProgressGraceRounds == 0 &&
            infos.isNotEmpty()) return Signal(
            LoopGuardReason.NO_PROGRESS_ROUNDS,
            "$roundsSinceHardProgress tool rounds passed with no distinct change or todo update",
        )
        // Repeated tool-discovery/schema failures steer once with the
        // exact name the errors named. They are excluded from error
        // thrashing below, so guessing wrong names can never escalate
        // to answer-only and block the corrected call.
        if (!discoverySteeredInEpoch && discoveryRoundsInEpoch >= DISCOVERY_STEER_ROUNDS &&
            infos.any { it.discoveryHint != null }) {
            val exact = infos.firstNotNullOfOrNull { it.discoveryHint }
                ?: epochCalls.lastOrNull { it.discoveryHint != null }?.discoveryHint
            return Signal(
                LoopGuardReason.TOOL_DISCOVERY,
                "Tool discovery failed $discoveryRoundsInEpoch rounds" +
                    (exact?.let { "; the exact tool is $it" } ?: ""),
            )
        }
        // Error thrashing first: same normalized error, or error round
        // after error round with no progress in between.
        val currentErrorFps = infos.mapNotNull { it.errorFp }.toSet()
        for (fp in currentErrorFps) {
            val count = epochCalls.count { it.errorFp == fp }
            if (count >= config.sameErrorThreshold) {
                val tool = infos.first { it.errorFp == fp }.name
                return Signal(
                    LoopGuardReason.ERROR_THRASHING,
                    "$tool failed with the same normalized error $count times",
                )
            }
        }
        if (infos.any { it.errorFp != null } && errorRoundsInEpoch >= config.errorRoundsThreshold) {
            return Signal(
                LoopGuardReason.ERROR_THRASHING,
                "Tool rounds kept failing ($errorRoundsInEpoch error rounds)",
            )
        }

        val pollingRound = infos.isNotEmpty() && infos.all { it.polling }
        if (!pollingRound && infos.isNotEmpty()) {
            detectCycle()?.let { return it }

            for (info in infos) {
                if (info.name == "todo_write") continue
                val count = epochCalls.count { it.exactSig == info.exactSig }
                if (count >= config.exactRepeatThreshold) {
                    return Signal(
                        LoopGuardReason.EXACT_REPEAT,
                        "The same ${info.name} call repeated $count times",
                    )
                }
            }
            for (info in infos) {
                if (info.name == "todo_write" || info.fuzzyKey == null) continue
                val count = epochCalls.count { other ->
                    other.fuzzyKey == info.fuzzyKey &&
                        (other.fuzzySig == info.fuzzySig ||
                            jaccard(other.fuzzyTokens, info.fuzzyTokens) >= config.fuzzySimilarity ||
                            tokenSubset(other.fuzzyTokens, info.fuzzyTokens))
                }
                if (count >= config.fuzzyRepeatThreshold) {
                    return Signal(
                        LoopGuardReason.FUZZY_REPEAT,
                        "Near-identical ${info.name} calls repeated $count times",
                    )
                }
            }
            for (info in infos) {
                if (info.name == "todo_write") continue
                val fp = info.resultFp ?: continue
                if (info.ok != true) continue
                val count = epochCalls.count { it.ok == true && it.resultFp == fp }
                if (count >= config.resultStagnationThreshold) {
                    return Signal(
                        LoopGuardReason.RESULT_STAGNATION,
                        "Results stopped changing (same normalized result $count times)",
                    )
                }
            }
        }

        for (info in infos) {
            val fp = info.todoFp ?: continue
            val count = epochCalls.count { it.todoFp == fp }
            if (count >= config.todoSameThreshold) {
                return Signal(
                    LoopGuardReason.TODO_NO_PROGRESS,
                    "The same todo list was written $count times",
                )
            }
        }

        if (pollingRound && pollStagnantRounds >= config.pollingStagnationThreshold) {
            return Signal(
                LoopGuardReason.POLLING_STAGNATION,
                "Polling returned the same normalized status $pollStagnantRounds times",
            )
        }

        textSignal(text, epochTexts, LoopGuardReason.TEXT_REPETITION, "assistant text")
            ?.let { return it }
        textSignal(thinking, epochThinking, LoopGuardReason.THINKING_REPETITION, "thinking")
            ?.let { return it }
        return null
    }

    private fun detectCycle(): Signal? {
        for (period in intArrayOf(2, 3)) {
            val window = cycleHistory.takeLast(period * 2)
            if (window.size < period * 2) continue
            val first = window.subList(0, period).map { it.cycleSig }
            val second = window.subList(period, period * 2).map { it.cycleSig }
            if (first != second) continue
            if (first.toSet().size != period) continue
            // A repeat that brought a new result is monitoring, not a loop.
            if (window.subList(period, period * 2).any { it.progressResult }) continue
            val names = window.subList(0, period).joinToString(" then ") { it.name }
            return Signal(
                LoopGuardReason.CYCLE,
                "Calls cycled $names then $names with no new result",
            )
        }
        return null
    }

    private fun textSignal(
        raw: String,
        history: List<TextEntry>,
        reason: LoopGuardReason,
        label: String,
    ): Signal? {
        if (raw.isBlank()) return null
        // One response repeating the same sentence over and over is a loop
        // even before it repeats across rounds.
        val sentences = raw.split(SENTENCE_SPLIT)
            .map { normalizeLoose(it) }
            .filter { it.length >= MIN_SENTENCE_CHARS }
        val worstSentence = sentences.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
        if (worstSentence >= SENTENCE_REPEAT_THRESHOLD) {
            return Signal(reason, "The same $label sentence repeated $worstSentence times in one round")
        }
        val entry = textEntry(raw) ?: return null
        val count = history.count { other ->
            other.fingerprint == entry.fingerprint ||
                jaccard(other.tokens, entry.tokens) >= config.textSimilarity
        }
        if (count >= config.textRepeatThreshold) {
            return Signal(reason, "The same $label repeated $count times")
        }
        return null
    }

    private fun textEntry(raw: String): TextEntry? {
        if (raw.isBlank()) return null
        val normalized = normalizeLoose(raw.take(MAX_TEXT_CHARS))
        val tokens = normalized.split(' ').filter { it.isNotEmpty() }.toSet()
        if (normalized.length < MIN_TEXT_CHARS || tokens.size < MIN_TEXT_TOKENS) return null
        return TextEntry(fingerprint(normalized), tokens)
    }

    /** Same call plus or minus a trailing argument or flag value. */
    private fun tokenSubset(a: Set<String>, b: Set<String>): Boolean =
        minOf(a.size, b.size) >= 2 && (a.containsAll(b) || b.containsAll(a))

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val intersection = a.count { it in b }
        val union = a.size + b.size - intersection
        return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    // -- Call analysis ------------------------------------------------------

    private fun analyze(
        call: ToolCallData,
        result: ToolResult?,
        readOnlyNames: Set<String>?,
    ): CallEntry {
        val args = parseArgs(call.argumentsJson)
        val exactSig = call.name + ":" + canonicalArgs(call.argumentsJson, args)
        val command = stringArg(args, "command", "cmd", "script")
        // A bg_list that blocks server-side is one wait, not polling:
        // repeated long waits must not accumulate stagnation strikes.
        val bgWait = call.name == "bg_list" &&
            ((args["wait_seconds"] as? Number)?.toInt() ?: 0) >= 30
        // Polling classification exempts exact/result stagnation; the
        // bgWait flag separately keeps waits out of poll strikes.
        val polling = isPolling(call.name, command)
        val todoFp = if (call.name == "todo_write") todoFingerprint(args, call.argumentsJson) else null
        val mutationCandidate = isMutationCandidate(call.name, command, readOnlyNames) && sleepSecondsIn(command) == 0
        val ok = result?.ok

        val normalizedResult = result?.let { normalizeLoose(it.output.take(MAX_RESULT_CHARS)) }
        val substantive = normalizedResult != null &&
            normalizedResult.length >= MIN_RESULT_CHARS &&
            call.name != "todo_write"
        val resultFp = if (substantive) fingerprint(normalizedResult!!) else null
        // Wrong-tool, load-first, and schema errors are discovery, not
        // thrashing: they carry the correction in the result, and
        // counting them toward answer-only blocked the corrected call
        // on device. Exact repeats of one call still count as repeats.
        val discoveryHint = if (result != null && !result.ok &&
            DISCOVERY_MARKERS.any { it in result.output }
        ) DISCOVERY_HINT.find(result.output)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
            ?: call.name else null
        val loopBreakerRefusal = result != null && !result.ok &&
            result.output.trimStart().startsWith("Loop breaker:", ignoreCase = true)
        val errorFp = when {
            // Escalation suffixes (STOP / HARD STOP / counts) change the
            // bytes per attempt; fingerprint the refusal itself so
            // same-error detection sees one error, not three.
            loopBreakerRefusal -> fingerprint("loop breaker " + call.name)
            discoveryHint == null && result != null && !result.ok &&
                normalizedResult != null && normalizedResult.length >= MIN_ERROR_CHARS ->
                fingerprint(normalizedResult)
            else -> null
        }

        val newResult = ok == true && resultFp != null && resultFp !in seenResultFps
        val pollNumbersMoved = polling && ok == true &&
            pollNumbers(result.output).let { sig ->
                sig.isNotEmpty() && lastPollNumberSig != null && sig != lastPollNumberSig
            }
        val fuzzy = fuzzyFor(call.name, args, command)
        // A fuzzy variant of an earlier call that produced the same result
        // is a repeat wearing a disguise, not a distinct mutation: shell
        // and python variants must not reset the epoch by rewording.
        val fuzzyRepeatOfPrevious = fuzzy != null &&
            (epochCalls + cycleHistory).any { previous ->
                previous.ok == true && previous.resultFp == resultFp &&
                    previous.fuzzyKey == fuzzy.key &&
                    (previous.fuzzySig == fuzzy.sig ||
                        jaccard(previous.fuzzyTokens, fuzzy.tokens) >= config.fuzzySimilarity ||
                        tokenSubset(previous.fuzzyTokens, fuzzy.tokens))
            }
        val distinctMutation = mutationCandidate && ok == true &&
            exactSig !in seenMutationSigs && !fuzzyRepeatOfPrevious
        val todoChanged = todoFp != null && ok == true && todoFp != lastTodoFp
        // Successful but useless: a non-mutating, non-polling call whose
        // result is empty/short/generic, an explicit no-result, or a
        // dedupe pointer. A substantive changing result is monitoring
        // and never counts; mutations keep exact-repeat handling.
        val autoAnsweredAsk = call.name == "ask_user" && ok == true &&
            result?.output?.trimStart()?.startsWith(QuestionAutoContinue.AUTO_ANSWER_PREFIX) == true
        val uselessSuccess = ok == true && !mutationCandidate && !polling && !bgWait &&
            call.name != "todo_write" && call.name != "ask_user" &&
            normalizedResult != null &&
            (resultFp == null || USELESS_RESULT.containsMatchIn(normalizedResult))
        return CallEntry(
            name = call.name,
            exactSig = exactSig,
            cycleSig = todoFp?.let { "todo:$it" } ?: fuzzy?.sig ?: exactSig,
            fuzzyKey = fuzzy?.key,
            fuzzySig = fuzzy?.sig,
            fuzzyTokens = fuzzy?.tokens ?: emptySet(),
            ok = ok,
            resultFp = resultFp,
            errorFp = errorFp,
            polling = polling,
            bgWait = bgWait,
            todoFp = todoFp,
            mutationCandidate = mutationCandidate,
            distinctMutation = distinctMutation,
            todoChanged = todoChanged,
            // A useless success is never progress, even when its pointer
            // text is new: counting it reset strikes/epoch, so dedupe and
            // loop-guard refusals laundered the loop they reported.
            // An auto-answered question is the model agreeing with
            // itself: its fresh-looking result must not reset strikes
            // or the epoch, or ask/auto-continue launders any loop.
            progressResult = (newResult && !uselessSuccess && !autoAnsweredAsk) || pollNumbersMoved,
            sleepSeconds = sleepSecondsIn(command),
            timedOut = result != null && !result.ok && TIMEOUT_MARKER.containsMatchIn(result.output),
            discoveryHint = discoveryHint,
            uselessSuccess = uselessSuccess,
            loopBreakerRefusal = loopBreakerRefusal,
            autoAnsweredAsk = autoAnsweredAsk,
        )
    }

    private data class Fuzzy(val key: String, val sig: String, val tokens: Set<String>)

    private fun fuzzyFor(name: String, args: Map<String, Any?>, command: String?): Fuzzy? {
        if (name in SHELL_TOOLS) return command?.let { shellFuzzy(it) }
        if (name.contains("python") || name == "execute_code" || name == "run_code") {
            val code = stringArg(args, "code", "script", "command") ?: return null
            val tokens = codeTokens(code)
            if (tokens.isEmpty()) return null
            return Fuzzy("python:code", "python:code:" + tokens.joinToString(" "), tokens.toSet())
        }
        if (name in READ_TOOLS || name.startsWith("read_") || name.startsWith("search_")) {
            val path = stringArg(args, "path", "file", "file_path", "filepath", "filename")
            val query = stringArg(args, "query", "pattern", "q")
            val other = stringArg(args, "url", "name", "id", "artifact_id", "ref")
            return when {
                name in SEARCH_TOOLS && query != null -> {
                    val tokens = normalizeLoose(query).split(' ').filter { it.isNotEmpty() }
                    if (tokens.isEmpty()) null
                    else Fuzzy("search:$name", "search:$name:" + tokens.joinToString(" "), tokens.toSet())
                }
                name == "grep" && query != null -> {
                    val target = path?.let { normalizePath(it) } ?: ""
                    Fuzzy(
                        "grep:" + normalizeLoose(query),
                        "grep:" + normalizeLoose(query) + ":" + target,
                        setOf("grep", normalizeLoose(query), target).filter { it.isNotEmpty() }.toSet(),
                    )
                }
                path != null -> {
                    val target = normalizePath(path)
                    val kind = if (name == "list_dir") "list" else "read"
                    Fuzzy("target:$target", "$kind:$target", setOf(kind, target))
                }
                other != null -> {
                    val target = other.trim().lowercase().removeSuffix("/")
                    Fuzzy("target:$target", "read:$target", setOf("read", target))
                }
                query != null -> {
                    val tokens = normalizeLoose(query).split(' ').filter { it.isNotEmpty() }
                    if (tokens.isEmpty()) null
                    else Fuzzy("search:$name", "search:$name:" + tokens.joinToString(" "), tokens.toSet())
                }
                else -> null
            }
        }
        return null
    }

    private fun shellFuzzy(command: String): Fuzzy? {
        val segments = splitShellSegments(command)
            .map { tokenizeShell(it) }
            .filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        var first = segments.first()
        // A leading cd changes directory, not intent.
        if (first.first().substringAfterLast('/') == "cd" && segments.size > 1) {
            first = segments[1]
        }
        val tokens = first.dropWhile { ENV_ASSIGN.matches(it) }
        if (tokens.isEmpty()) return null
        val verb = tokens.first().substringAfterLast('/').lowercase()
        val rest = tokens.drop(1)
        val plain = rest.filter { !it.startsWith("-") && !PURE_NUMBER.matches(it) }
            .map { normalizePath(it) }

        return when {
            verb in READ_VERBS -> {
                val target = plain.firstOrNull() ?: return null
                Fuzzy("target:$target", "read:$target", setOf("read", target))
            }
            verb == "ls" -> {
                val target = plain.firstOrNull() ?: "."
                Fuzzy("target:$target", "list:$target", setOf("list", target))
            }
            verb in GREP_VERBS -> {
                val pattern = plain.firstOrNull() ?: return null
                val target = plain.getOrNull(1) ?: ""
                Fuzzy(
                    "grep:" + normalizeLoose(pattern),
                    "grep:" + normalizeLoose(pattern) + ":" + target,
                    setOf("grep", normalizeLoose(pattern), target).filter { it.isNotEmpty() }.toSet(),
                )
            }
            verb == "python" || verb == "python3" -> {
                val codeIndex = rest.indexOf("-c")
                when {
                    codeIndex >= 0 && codeIndex + 1 < rest.size -> {
                        val code = codeTokens(rest[codeIndex + 1])
                        if (code.isEmpty()) null
                        else Fuzzy("python:code", "python:code:" + code.joinToString(" "), code.toSet())
                    }
                    rest.contains("-m") -> {
                        val module = plain.firstOrNull() ?: return null
                        val tail = plain.drop(1)
                        Fuzzy(
                            "python:module:$module",
                            "python:module:$module:" + tail.joinToString(" "),
                            (listOf("python", module) + tail).toSet(),
                        )
                    }
                    else -> {
                        val script = plain.firstOrNull() ?: return null
                        val tail = plain.drop(1)
                        Fuzzy(
                            "python:script:$script",
                            "python:script:$script:" + tail.joinToString(" "),
                            (listOf("python", script) + tail).toSet(),
                        )
                    }
                }
            }
            verb == "git" -> {
                val sub = plain.firstOrNull() ?: return null
                val tail = plain.drop(1)
                Fuzzy(
                    "shell:git:$sub",
                    "shell:git:" + (listOf(sub) + tail).joinToString(" "),
                    (listOf("git", sub) + tail).toSet(),
                )
            }
            else -> {
                val all = (listOf(verb) + plain).filter { it.isNotEmpty() }
                Fuzzy("shell:$verb", "shell:" + all.joinToString(" "), all.toSet())
            }
        }
    }

    private fun isMutationCandidate(
        name: String,
        command: String?,
        readOnlyNames: Set<String>?,
    ): Boolean {
        if (name == "todo_write" || name == "ask_user") return false
        if (readOnlyNames != null && name in readOnlyNames) return false
        if (name in KNOWN_READ_ONLY) return false
        if (name.startsWith("read_") || name.startsWith("list_") || name.startsWith("search_") ||
            name.startsWith("get_") || name.startsWith("view_") ||
            name.endsWith("_list") || name.endsWith("_status") || name.endsWith("_search")
        ) return false
        if (name in SHELL_TOOLS && command != null && shellReadOnly(command)) return false
        return true
    }

    /**
     * Conservative shell read classifier, mirroring the dedupe policy:
     * plain read verbs, pipelines and && chains of them, and app-state
     * scripts. Anything with redirection, substitution, backgrounding, a
     * semicolon, a time-varying verb, or an unknown verb is mutating.
     */
    private fun shellReadOnly(command: String): Boolean {
        val text = command.trim()
        if (text.isEmpty() || text.any { it == '\n' || it == '>' || it == '<' || it == '`' }) return false
        if ("\u0024(" in text || "\u0024{" in text || "||" in text || ";" in text) return false
        if (TIME_VERBS.containsMatchIn(text.lowercase())) return false
        if (SINGLE_AMP.containsMatchIn(text)) return false
        val segments = splitShellSegments(text)
        return segments.isNotEmpty() && segments.all { segmentReadOnly(it) }
    }

    private fun segmentReadOnly(segment: String): Boolean {
        val tokens = tokenizeShell(segment)
        if (tokens.isEmpty()) return false
        val plain = tokens.dropWhile { ENV_ASSIGN.matches(it) }
        if (plain.isEmpty()) return false
        val verb = plain.first().substringAfterLast('/').lowercase()
        val rest = plain.drop(1)
        return when (verb) {
            in READ_VERBS, "wc", "ls", "stat", "file", "pwd", "sha256sum", "md5sum",
            "readlink", "realpath", "basename", "dirname", "echo", "printf" ->
                rest.none { it == "-i" || it == "--in-place" }
            in GREP_VERBS -> rest.none { it.startsWith("--pre") }
            "sed" -> rest.any { it == "-n" || it.startsWith("-n") } && rest.none { it.startsWith("-i") }
            "git" -> rest.firstOrNull { !it.startsWith("-") } in GIT_READ_SUBCOMMANDS &&
                rest.none { it in setOf("-D", "-d", "--delete", "--force") }
            "sh", "bash", "zsh" -> appStateScript(rest, ".sh")
            "python", "python3" -> appStateScript(rest, ".py")
            else -> (verb == "app-state.sh" || verb == "app_state.sh") &&
                rest.none { ReadOnlyToolCallPolicy.mutatingFlag(it) }
        }
    }

    private fun appStateScript(rest: List<String>, extension: String): Boolean {
        if (rest.any { it in setOf("-c", "-m", "-e", "--eval") }) return false
        val script = rest.firstOrNull { !it.startsWith("-") } ?: return false
        if (!script.endsWith(extension)) return false
        val base = script.substringAfterLast('/').lowercase()
        return base in setOf("app-state$extension", "app_state$extension") &&
            rest.none { ReadOnlyToolCallPolicy.mutatingFlag(it) }
    }

    /** Total seconds a shell command asks to sleep, 0 when it does not. */
    private fun sleepSecondsIn(command: String?): Int {
        if (command == null) return 0
        return SLEEP_ARG.findAll(command.lowercase()).sumOf { match ->
            val value = match.groupValues[1].toDoubleOrNull() ?: 0.0
            val multiplier = when (match.groupValues[2]) {
                "m" -> 60.0
                "h" -> 3600.0
                else -> 1.0
            }
            (value * multiplier).toInt()
        }
    }

    private fun isPolling(name: String, command: String?): Boolean {
        if (name == "bg_list" || name == "browser_wait_for") return true
        if (name.contains("poll") || name.contains("wait_for")) return true
        if (command == null) return false
        val text = command.lowercase()
        if (POLL_COMMAND.containsMatchIn(text)) return true
        val buildWait = BUILD_WORD.containsMatchIn(text) && WAIT_WORD.containsMatchIn(text)
        return buildWait
    }

    /** Percentages and done/total fractions: movement here is real build
     *  progress even though elapsed time in the same output is noise. */
    private fun pollNumbers(output: String): String {
        val percents = PERCENT.findAll(output).map { it.groupValues[1] }.toList()
        val fractions = FRACTION.findAll(output).map { "${it.groupValues[1]}/${it.groupValues[2]}" }.toList()
        return (percents.map { "$it%" } + fractions).joinToString(",")
    }

    private fun pollNumberSig(
        calls: List<ToolCallData>,
        results: Map<String, ToolResult>,
    ): String? {
        var sig: String? = null
        for (call in calls) {
            val result = results[call.id] ?: continue
            if (!result.ok) continue
            val command = stringArg(parseArgs(call.argumentsJson), "command", "cmd", "script")
            if (!isPolling(call.name, command)) continue
            val numbers = pollNumbers(result.output)
            if (numbers.isNotEmpty()) sig = numbers
        }
        return sig
    }

    // -- Normalization ------------------------------------------------------

    /**
     * Loose normalization for results and text: case, punctuation, numbers,
     * times, durations, percentages, sizes, UUIDs and long hex ids are all
     * noise, so output that only changed in those is stagnant, not new.
     */
    private fun normalizeLoose(raw: String): String {
        var text = raw.lowercase()
        text = UUID_RE.replace(text, " id ")
        text = URL_RE.replace(text, " url ")
        text = ISO_TIME_RE.replace(text, " time ")
        text = CLOCK_RE.replace(text, " time ")
        text = DATE_RE.replace(text, " date ")
        text = DURATION_RE.replace(text, " duration ")
        text = PERCENT_RE.replace(text, " percent ")
        text = SIZE_RE.replace(text, " size ")
        text = HEX_RE.replace(text, " id ")
        text = NUMBER_RE.replace(text, " # ")
        text = NON_WORD_RE.replace(text, " ")
        return text.trim().replace(WHITESPACE_RE, " ")
    }

    private fun fingerprint(normalized: String): String {
        var hash = -3750763034362895579L // FNV-1a 64 offset basis
        for (c in normalized) {
            hash = hash xor c.code.toLong()
            hash *= 1099511628211L // FNV prime
        }
        return java.lang.Long.toUnsignedString(hash, 16) + ":" + normalized.length
    }

    private fun normalizePath(path: String): String {
        var text = path.trim().trim('"', '\'')
        while (text.startsWith("./")) text = text.removePrefix("./")
        text = text.replace(Regex("/{2,}"), "/")
        if (text.length > 1) text = text.removeSuffix("/")
        return text
    }

    private fun codeTokens(code: String): List<String> =
        CODE_TOKEN.findAll(code.substringBefore('#').lowercase()).map { it.value }.toList()

    private fun todoFingerprint(args: Map<String, Any?>, rawArgs: String): String {
        val todos = args["todos"]
        val items: List<Pair<String, String>> = when (todos) {
            is String -> parseTodoItems(parseJson(todos)) ?: regexTodoItems(todos)
            is List<*> -> parseTodoItems(todos) ?: emptyList()
            else -> regexTodoItems(rawArgs)
        }
        if (items.isEmpty()) return fingerprint(normalizeLoose(rawArgs))
        val joined = items.joinToString("\n") { (content, status) ->
            normalizeLoose(content) + "|" + normalizeTodoStatus(status)
        }
        return fingerprint(joined)
    }

    private fun parseTodoItems(value: Any?): List<Pair<String, String>>? {
        val list = value as? List<*> ?: return null
        val out = mutableListOf<Pair<String, String>>()
        for (item in list) {
            val map = item as? Map<*, *> ?: return null
            val content = (map["content"] ?: map["title"] ?: map["task"]) as? String ?: return null
            val status = (map["status"] ?: map["state"]) as? String ?: "pending"
            out += content to status
        }
        return out
    }

    private fun regexTodoItems(raw: String): List<Pair<String, String>> {
        val contents = TODO_CONTENT.findAll(raw).map { it.groupValues[1] }.toList()
        val statuses = TODO_STATUS.findAll(raw).map { it.groupValues[1] }.toList()
        return contents.mapIndexed { index, content ->
            content to (statuses.getOrNull(index) ?: "pending")
        }
    }

    private fun normalizeTodoStatus(status: String): String =
        when (status.trim().lowercase().replace('-', '_').replace(' ', '_')) {
            "done", "complete", "completed", "finished" -> "completed"
            "doing", "in_progress", "inprogress", "active", "started" -> "in_progress"
            else -> "pending"
        }

    // -- Shell tokenizing ---------------------------------------------------

    private fun splitShellSegments(command: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                quote != null -> {
                    current.append(c)
                    if (c == quote) quote = null
                    i++
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    current.append(c)
                    i++
                }
                c == '|' || c == ';' || c == '\n' -> {
                    out += current.toString()
                    current.clear()
                    i++
                    if (i < command.length && command[i] == '|') i++
                }
                c == '&' && i + 1 < command.length && command[i + 1] == '&' -> {
                    out += current.toString()
                    current.clear()
                    i += 2
                }
                else -> {
                    current.append(c)
                    i++
                }
            }
        }
        out += current.toString()
        return out.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun tokenizeShell(segment: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < segment.length) {
            while (i < segment.length && segment[i].isWhitespace()) i++
            if (i >= segment.length) break
            val sb = StringBuilder()
            var quote: Char? = null
            while (i < segment.length) {
                val c = segment[i]
                if (quote != null) {
                    if (c == quote) quote = null
                    else if (c == '\\' && quote == '"' && i + 1 < segment.length) {
                        sb.append(segment[i + 1])
                        i++
                    } else sb.append(c)
                    i++
                } else if (c == '\'' || c == '"') {
                    quote = c
                    i++
                } else if (c == '\\' && i + 1 < segment.length) {
                    sb.append(segment[i + 1])
                    i += 2
                } else if (c.isWhitespace()) break
                else {
                    sb.append(c)
                    i++
                }
            }
            if (sb.isNotEmpty()) out += sb.toString()
        }
        return out
    }

    // -- Minimal JSON -------------------------------------------------------
    // Just enough to canonicalize arguments and read string fields, tolerant
    // of the malformed JSON weak models emit. No serialization dependency.

    private fun parseArgs(argumentsJson: String): Map<String, Any?> {
        val parsed = parseJson(argumentsJson) as? Map<*, *> ?: return emptyMap()
        @Suppress("UNCHECKED_CAST")
        return parsed as Map<String, Any?>
    }

    private fun canonicalArgs(argumentsJson: String, args: Map<String, Any?>): String {
        if (args.isEmpty()) {
            val parsed = parseJson(argumentsJson)
            if (parsed == null) return argumentsJson.trim().replace(WHITESPACE_RE, " ")
            return canonicalJson(parsed)
        }
        return canonicalJson(args)
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        null -> "null"
        is Map<*, *> -> value.entries
            .sortedBy { it.key.toString() }
            .joinToString(",", "{", "}") { "\"${it.key}\":${canonicalJson(it.value)}" }
        is List<*> -> value.joinToString(",", "[", "]") { canonicalJson(it) }
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
        is Double -> if (value == value.toLong().toDouble()) value.toLong().toString()
            else value.toString()
        else -> value.toString()
    }

    private fun stringArg(args: Map<String, Any?>, vararg keys: String): String? {
        for (key in keys) {
            when (val value = args[key]) {
                is String -> if (value.isNotBlank()) return value
                is Double -> return canonicalJson(value)
                else -> Unit
            }
        }
        return null
    }

    private fun parseJson(raw: String): Any? {
        val parser = JsonParser(raw)
        val value = parser.parseValue() ?: return null
        parser.skipWhitespace()
        return if (parser.atEnd()) value else null
    }

    private class JsonParser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (index >= text.length) return null
            return when (text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> parseNumber()
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            if (!text.startsWith(word, index)) return null
            index += word.length
            return value
        }

        private fun parseObject(): Map<String, Any?>? {
            index++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return out
            }
            while (index < text.length) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"') return null
                val key = parseString() ?: return null
                skipWhitespace()
                if (index >= text.length || text[index] != ':') return null
                index++
                // A JSON null value and a parse failure both read as null
                // here; canonical form stays stable either way.
                out[key] = parseValue()
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == '}') {
                    index++
                    return out
                }
                return null
            }
            return null
        }

        private fun parseArray(): List<Any?>? {
            index++ // [
            val out = mutableListOf<Any?>()
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return out
            }
            while (index < text.length) {
                out += parseValue()
                skipWhitespace()
                if (index < text.length && text[index] == ',') {
                    index++
                    continue
                }
                if (index < text.length && text[index] == ']') {
                    index++
                    return out
                }
                return null
            }
            return null
        }

        private fun parseString(): String? {
            index++ // opening quote
            val sb = StringBuilder()
            while (index < text.length) {
                val c = text[index]
                when {
                    c == '"' -> {
                        index++
                        return sb.toString()
                    }
                    c == '\\' && index + 1 < text.length -> {
                        val next = text[index + 1]
                        when (next) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = text.substring(index + 2, minOf(index + 6, text.length))
                                val code = hex.toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                index += 4
                            }
                            else -> sb.append(next)
                        }
                        index += 2
                    }
                    else -> {
                        sb.append(c)
                        index++
                    }
                }
            }
            return null
        }

        private fun parseNumber(): Double? {
            val start = index
            while (index < text.length && text[index] in "-+0123456789.eE") index++
            if (start == index) return null
            return text.substring(start, index).toDoubleOrNull()
        }
    }

    companion object {
        private const val MAX_EPOCH_CALLS = 256
        private const val MAX_CYCLE_HISTORY = 64
        private const val MAX_TEXT_ENTRIES = 64
        private const val MAX_SEEN = 512
        private const val MAX_RESULT_CHARS = 12_000
        private const val MAX_TEXT_CHARS = 8_000
        private const val MIN_RESULT_CHARS = 24
        private const val MIN_ERROR_CHARS = 8
        private const val MIN_TEXT_CHARS = 40
        private const val MIN_TEXT_TOKENS = 8
        private const val MIN_SENTENCE_CHARS = 30
        private const val SENTENCE_REPEAT_THRESHOLD = 4
        private const val DISCOVERY_STEER_ROUNDS = 3
        private const val THRASH_FAILED_THRESHOLD = 2
        private const val THRASH_EDIT_THRESHOLD = 3
        private val EDIT_TOOLS = setOf(
            "edit_file", "write_file", "multi_edit", "apply_patch",
            "move_file", "delete_file", "create_dir", "file_restore",
        )
        /** Targets whose behavior is another app's rendering/API, not
         *  this codebase: research after the first failed hypothesis. */
        private val THIRD_PARTY_MARKERS = listOf(
            ".obsidian", "obsidian", "codemirror", "cm6", "/plugins/",
            "internal-embed", ".css", "snippet",
        )
        private val VERIFY_FAILURE = Regex(
            "still failing|still clipped|still broken|still wrong|not fixed|" +
                "verification failed|verify failed|mismatch|does not match|" +
                "no improvement|unchanged after|\\bFAIL\\b|failed verification",
            RegexOption.IGNORE_CASE,
        )
        private val VERIFY_SUCCESS = Regex(
            "verified fixed|fix verified|verification passed|verify passed|" +
                "now matches|no longer clipped|no longer failing|all checks pass|" +
                "verified:.*(?:fixed|pass|match)",
            RegexOption.IGNORE_CASE,
        )
        private val TRIVIAL_LOCAL_ERROR = Regex(
            "SyntaxError|NameError|AttributeError.*NoneType|IndentationError",
        )
        /** Explicit no-result success, matched on normalized text (numbers
         *  already folded to #). Strong phrases anywhere; weaker words
         *  only anchored at the start, so a substantive result that merely
         *  mentions "unchanged" mid-text is not called useless. */
        private val USELESS_RESULT = Regex(
            "no results|no matches|no match found|nothing found|no output|" +
                "deduped this exact|already ran in this turn|" +
                // Refusals and already-loaded pointers (device turn:
                // repeated tool_search select:file_history): success
                // carrying no new information, however long the note is.
                "requested repeatedly in this turn|already loaded earlier|" +
                "^loop guard this exact|" +
                "^(no|nothing|empty|unchanged|already up to date|not found)\\b",
        )
        private val DISCOVERY_MARKERS = listOf(
            "Unknown tool:", "Not a deferred tool:",
            "is a deferred tool and has not been loaded",
            "Missing required argument:", "Invalid tool arguments:",
            "received empty arguments", "is unavailable in this session right now",
        )
        private val DISCOVERY_HINT = Regex(
            "Did you mean ([a-z0-9_]+)|select:([a-z0-9_]+)|That is ([a-z0-9_]+),",
        )

        private val SHELL_TOOLS = setOf("shell", "shell_background", "device_owner_shell")
        private val READ_VERBS = setOf("cat", "head", "tail", "less", "more")
        private val GREP_VERBS = setOf("grep", "rg", "egrep", "fgrep")
        private val GIT_READ_SUBCOMMANDS = setOf(
            "status", "diff", "log", "show", "rev-parse", "branch", "ls-files", "describe",
        )
        private val SEARCH_TOOLS = setOf(
            "search_files", "web_search", "memory_search", "search_chats",
            "search_agent_knowledge", "github_search",
        )
        private val READ_TOOLS = setOf(
            "read_file", "read_artifact", "read_tool_output", "file_info", "list_dir",
            "grep", "search_files", "memory_read", "skill_view", "reference_read",
            "github_file", "web_fetch", "browser_read", "read_chat_text", "read_chat_snippet",
            "search_chats", "memory_search", "web_search", "recall", "search_agent_knowledge",
            "codegraph_explore", "codegraph_node", "codegraph_impact", "codegraph_affected",
            "file_history", "git_status", "git_diff", "git_log", "git_show", "git_branch",
            "skills_list", "visual_guide", "read_image", "recent_chats",
        )
        private val KNOWN_READ_ONLY = READ_TOOLS + setOf(
            "bg_list", "browser_get_dom", "browser_get_logs", "browser_get_url",
            "browser_screenshot", "browser_wait_for", "env_status", "doctor",
            "pkg_list", "pkg_search", "automation_list", "github_search",
            "view_chat_image", "zoom_chat_image", "tool_search",
            "app_settings_find", "offer_code_handoff",
        )

        private val ENV_ASSIGN = Regex("^[A-Za-z_][A-Za-z0-9_]*=")
        private val PURE_NUMBER = Regex("^-?\\d+(\\.\\d+)?$")
        private val TIME_VERBS = Regex("\\b(date|time|now|today)\\b")
        private val SINGLE_AMP = Regex("(?<!&)&(?!&)")
        private val POLL_COMMAND = Regex(
            "\\bsleep\\b|\\bwatch\\b|tail\\s+-[a-z]*f|gh\\s+run\\s+(watch|view)|" +
                "gh\\s+pr\\s+checks|\\bpoll\\b|kubectl\\s+(get|describe|logs)|" +
                "docker\\s+(ps|logs)|systemctl\\s+status|journalctl\\s+-[a-z]*f",
        )
        private val BUILD_WORD = Regex("\\b(build|ci|job|run|deploy|pipeline)\\b")
        private val WAIT_WORD = Regex("\\b(watch|status|view|list|sleep|poll|wait|check|checks)\\b")
        private val SLEEP_ARG = Regex("\\bsleep\\s+(\\d+(?:\\.\\d+)?)([smh])?\\b")
        private val TIMEOUT_MARKER = Regex(
            "hang guard: killed|killed after \\d+s timeout|timed out|timeout",
            RegexOption.IGNORE_CASE,
        )
        private val PERCENT = Regex("(\\d+(?:\\.\\d+)?)\\s*%")
        private val FRACTION = Regex("\\b(\\d+)\\s*/\\s*(\\d+)\\b")
        private val SENTENCE_SPLIT = Regex("[.!?\\n]+")
        private val CODE_TOKEN = Regex("[a-z_][a-z0-9_]*|\\d+(?:\\.\\d+)?")
        private val TODO_CONTENT = Regex("\"content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        private val TODO_STATUS = Regex("\"status\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

        private val UUID_RE = Regex(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
        )
        private val URL_RE = Regex("https?://\\S+")
        private val ISO_TIME_RE = Regex(
            "\\d{4}-\\d{2}-\\d{2}[t ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(z|[+-]\\d{2}:?\\d{2})?",
        )
        private val CLOCK_RE = Regex("\\b\\d{1,2}:\\d{2}(:\\d{2}(\\.\\d+)?)?\\s*(am|pm)?\\b")
        private val DATE_RE = Regex("\\b\\d{4}-\\d{2}-\\d{2}\\b|\\b\\d{1,2}/\\d{1,2}/\\d{2,4}\\b")
        private val DURATION_RE = Regex(
            "\\b\\d+(\\.\\d+)?\\s*(ms|millis|milliseconds|s|sec|secs|seconds|m|min|mins|minutes|h|hr|hrs|hours)\\b",
        )
        private val PERCENT_RE = Regex("\\b\\d+(\\.\\d+)?\\s*%")
        private val SIZE_RE = Regex("\\b\\d+(\\.\\d+)?\\s*(b|kb|mb|gb|tb|kib|mib|gib|bytes)\\b")
        private val HEX_RE = Regex("\\b0x[0-9a-f]+\\b|\\b[0-9a-f]{12,}\\b")
        private val NUMBER_RE = Regex("\\b\\d+(\\.\\d+)?\\b")
        private val NON_WORD_RE = Regex("[^a-z0-9#]+")
        private val WHITESPACE_RE = Regex("\\s+")
    }
}
