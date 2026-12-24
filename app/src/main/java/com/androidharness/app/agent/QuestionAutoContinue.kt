package com.androidharness.app.agent

import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformWhile

/**
 * What a Code question does when nobody answers it: which options the agent recommended,
 * the answer the app gives on its behalf, and the countdown that decides when.
 */
object QuestionAutoContinue {
    const val DELAY_MS = 5 * 60 * 1000L

    /**
     * The auto-continue statement in the committed identity harness
     * section (AgentEngine stableSections), shown only while the
     * setting is on. It must state the risk classifier's rule, not an
     * unconditional promise: the pre-r14 wording claimed every
     * unanswered ask_user continues with the recommendation, which
     * r13 made false for high-risk questions.
     *
     * Cache adoption: this rides the identity stable section, not the
     * frozen system prompt or a tool schema, so existing chats adopt
     * it append-only -- HarnessContext.appendIfChanged sees the new
     * identity hash and appends one superseding section at the end of
     * history ("newer one wins"); every byte before it stays cached.
     * The one-time cost per existing chat with the setting on is that
     * single re-committed identity section, after which the new bytes
     * are part of the cached prefix. With the setting off the line is
     * absent before and after, so identity bytes are unchanged and
     * adoption costs nothing. The frozen system-prompt and ask_user
     * tool-description guidance ("never recommend an option that
     * deletes data, spends money or cannot be undone") is stricter
     * than this line, not unsafe, and is deliberately left
     * byte-identical: changing frozen system bytes would rebuild
     * warm prefixes, and a tool-schema change would only adopt at a
     * compaction fold or in a new chat.
     */
    const val PROMPT_LINE =
        "Questions auto-continue only if safe/reversible: if nobody answers ask_user " +
            "in 5 minutes the app may continue with the recommended option; destructive, " +
            "privileged, permission/credential, purchase, policy-blocked or " +
            "publish/external actions never do."

    private val marker = Regex("\\s*[(\\[]\\s*recommended\\s*[)\\]]\\s*", RegexOption.IGNORE_CASE)

    /** Options with any "(Recommended)" label removed, since the card shows its own badge. */
    data class Options(val labels: List<String>, val recommended: List<Int>)

    /**
     * Resolves what the model recommended against the options it offered.
     *
     * [named] holds option texts or one-based numbers from the `recommended` argument. A label
     * that carries "(Recommended)" counts too. Without any usable hint the first option is the
     * recommendation, which the tool description tells the model to rely on. A single choice
     * keeps one recommendation; a multiple choice keeps every one it named.
     */
    fun resolve(options: List<String>, named: List<String>, multiSelect: Boolean): Options {
        if (options.isEmpty()) return Options(emptyList(), emptyList())
        val labels = options.map { clean(it) }
        val picked = linkedSetOf<Int>()
        options.forEachIndexed { index, text -> if (marker.containsMatchIn(text)) picked += index }
        named.map { it.trim() }.filter { it.isNotEmpty() }.forEach { hint ->
            val byText = labels.indexOfFirst { it.equals(clean(hint), ignoreCase = true) }
            val byNumber = hint.toIntOrNull()?.minus(1)?.takeIf { it in labels.indices }
            (if (byText >= 0) byText else byNumber)?.let { picked += it }
        }
        val chosen = picked.sorted().ifEmpty { listOf(0) }
        return Options(labels, if (multiSelect) chosen else chosen.take(1))
    }

    private fun clean(text: String) = marker.replace(text, " ").trim().ifEmpty { text.trim() }

    /** The answer for an unanswered question, or null when there is nothing to recommend. */
    fun answer(request: QuestionRequest): String? =
        request.recommended.mapNotNull(request.options::getOrNull).takeIf { it.isNotEmpty() }?.joinToString("; ")

    /**
     * Appended to every ask_user result. Device loop (4.1-78): the bare
     * "The user answered: ..." result read as a fresh user event, so the
     * model re-ran its end-of-turn worldbook checklist and carded the
     * report again, three times. Naming the result a continuation of
     * the same turn breaks that re-arming. History-append only: no
     * prefix or schema change, applies in existing chats immediately.
     */
    const val CONTINUATION_MARKER =
        "[ask_user decision received — continuation of the current turn, not a new request. " +
            "Continue directly; do not re-post your prior report or open another checkpoint " +
            "unless a new genuine decision blocks work.]"

    /** The wording the model gets back for a person's own answer, answer text first and intact. */
    fun answeredToolResult(answer: String): String =
        "The user answered: $answer\n$CONTINUATION_MARKER"

    /** Prefix of [toolResult]; the loop guard keys on it, so keep them in step. */
    const val AUTO_ANSWER_PREFIX = "The user did not answer within 5 minutes"

    /** The wording the model gets back, so it knows no person made this choice. */
    fun toolResult(answer: String): String =
        "$AUTO_ANSWER_PREFIX, so the app continued with the option you recommended: $answer. " +
            "This was not the user's own choice. Carry on with it, say in your next message that you did, and be ready to change course.\n" +
            CONTINUATION_MARKER

    // -- Risk classification ------------------------------------------------
    //
    // Silence is not consent. Auto-continue may pick a reversible,
    // low-stakes recommendation (apply rules with snapshots saved, use
    // Room over SQLDelight), but it must never silently approve a
    // destructive, irreversible, privileged, paid, credential, or
    // policy-blocked action: a model that asks "Delete everything?
    // [Yes (Recommended), No]" and waits five minutes has manufactured
    // approval nobody gave. High-risk questions get no countdown at
    // all; they wait for a person, who can still pick any option.
    //
    // What is classified is what auto-continue would approve: each
    // recommended option in the context of the question. A recommended
    // safe decline ("Keep both", "Don't delete", "Cancel") is allowed
    // even when the question is high-risk, because continuing with it
    // is the safe outcome. Anything else recommended under a high-risk
    // question is blocked, including noun answers ("Which database
    // should I drop? [staging]") that carry no verb of their own.
    // Keyword matching is deliberately conservative: a false positive
    // only means the question waits for its person, while a false
    // negative spends their silence on an action they never approved.
    // This is a backstop, not the only gate: tool approvals, the shell
    // denylist, and permission modes still apply to whatever runs next.

    enum class Risk { LOW, HIGH }

    /** Why a question may not auto-continue, or null when it may. */
    fun highRiskCategory(request: QuestionRequest): String? {
        if (request.options.isEmpty() || request.recommended.isEmpty()) return null
        val question = request.question.lowercase(Locale.ROOT)
        val questionCategory = categoryOf(question)
        for (index in request.recommended) {
            val label = request.options.getOrNull(index) ?: continue
            val description = request.descriptions.getOrNull(index).orEmpty()
            if (isSafeDecline(label)) continue
            // The recommended option itself names the risky action,
            // whatever the question framing ("Which cleanup? [Delete
            // all backups]"), or its description does.
            categoryOf(label.lowercase(Locale.ROOT))?.let { return it }
            categoryOf(description.lowercase(Locale.ROOT))?.let { return it }
            // A high-risk question with any non-decline recommendation
            // would be approved by silence, verb or no verb.
            if (questionCategory != null) return questionCategory
        }
        return null
    }

    fun risk(request: QuestionRequest): Risk =
        if (highRiskCategory(request) == null) Risk.LOW else Risk.HIGH

    /** True only when an unanswered question may continue on its own. */
    fun autoContinueAllowed(request: QuestionRequest): Boolean =
        answer(request) != null && risk(request) == Risk.LOW

    private fun categoryOf(text: String): String? =
        RISK_PATTERNS.firstOrNull { (_, pattern) -> pattern.containsMatchIn(text) }?.first

    /**
     * A recommendation that declines or preserves: "No", "Cancel",
     * "Keep both", "Don't delete it", "Leave as is". A label that also
     * carries an un-negated risky action ("Keep the new file, delete
     * the old") is not a decline, however it starts.
     */
    private fun isSafeDecline(label: String): Boolean {
        val text = label.trim().lowercase(Locale.ROOT)
        if (!SAFE_DECLINE.containsMatchIn(text)) return false
        val unNegated = NEGATED_RISK.replace(text, " ")
        return categoryOf(unNegated) == null
    }

    private val SAFE_DECLINE = Regex(
        "^(no|nope|not now|never|cancel|skip|abort|decline|keep|retain|preserve|wait|stop|" +
            "leave|do nothing|don't|do not|hold off|postpone|later)\\b",
    )

    /** "don't delete", "never share the password": the risky verb is refused, not chosen. */
    private val NEGATED_RISK = Regex(
        "\\b(don't|do not|never|no need to|not)\\s+(\\w+\\s+)?" +
            "(delete|remove|erase|wipe|purge|destroy|share|send|publish|post|buy|pay|grant|allow|install|run|resubmit)\\b" +
            "(\\s+(the|a|an|it|them|all|any))?(\\s+\\w+)?",
    )

    private val RISK_PATTERNS: List<Pair<String, Regex>> = listOf(
        // Policy-blocked resubmission: a 403 / user_blocked answer is a
        // refusal, never something silence may resubmit unchanged.
        "policy-blocked resubmission" to Regex(
            "\\b(user_blocked|403|resubmit\\w*|re-submit|blocked by policy|policy[- ]blocked|" +
                "retry the blocked|bypass (the )?(block|filter|policy|restriction|security|check|verification)|" +
                "circumvent|evade (the )?(filter|block|policy|detection)|" +
                "get around (the )?(block|filter|policy|restriction))\\b",
        ),
        // Destructive / irreversible data loss. Stems cover
        // delete/deletes/deleted/deleting and friends.
        "destructive" to Regex(
            "\\b((delet|eras|purg|destroy|shred|uninstall|remov|overwrit)\\w*|wipe|wiping|wiped|drop|factory reset|" +
                "format (the )?(drive|disk|storage|device|card|sd)|truncate|" +
                "clear (the )?(cache|data|history|all|everything|storage|cookies|logs?)|" +
                "reset (the )?(password|account|device|all|settings|data)|" +
                "irreversible|cannot be undone|can't be undone|can not be undone|no undo|" +
                "permanently (delete|remove|erase|destroy))\\b|\\brm\\s+-[a-z]*r\\b|\\bmkfs\\b|\\bdd\\s+if=",
        ),
        // Privileged shell / security weakening.
        "privileged" to Regex(
            "\\b(sudo|root access|as root|run as admin|administrator privileges|elevated privileges|privileged|" +
                "chmod|chown|setuid|disable (the )?(security|firewall|antivirus|2fa|two-factor|authentication|protection|verification))\\b",
        ),
        // Permission, credential, and access grants.
        "permission or credential grant" to Regex(
            "\\b(grant|allow|enable)\\w* (the )?(permission|access|admin|root|accessibility|device admin|install|control|full access)\\b|" +
                "\\b(share|sharing|send|sending|enter|entering|provide|providing|reveal|expose|give|paste|submit|type in)\\b[^.]{0,40}" +
                "\\b(password|credential|api key|access token|secret key|private key|otp|verification code)\\b|" +
                "\\b(password|credential|api key|access token|secret key|private key)\\b[^.]{0,30}" +
                "\\b(share|send|reveal|expose|give)\\b",
        ),
        // Purchases and money movement.
        "purchase or payment" to Regex(
            "\\b((buy|purchase|checkout|subscribe|refund)\\w*|place (the )?order|complete (the )?order|order (it|now)|" +
                "pay(?!\\s+attention)|pays|paying|payment|charge (the|my|your|a) (card|account)|transfer money|send money|wire transfer)\\b",
        ),
        // Irreversible external acts and production changes.
        "irreversible external action" to Regex(
            "\\b(publish\\w*|post (it|online|publicly)|send (the )?(email|message|reply|dm|notification)|" +
                "share (the )?(file|document|link|publicly)|deploy to production|push to production|" +
                "force[- ]push|git push --force|reset --hard|install (the )?(app|package|apk|software|unknown))\\b",
        ),
    )

    /**
     * Runs the countdown for one open question. [enabled] is the setting, [open] stays true
     * while the question is still waiting. Turning the setting off cancels the countdown for
     * this question; turning it on again counts a fresh five minutes from that moment. The
     * first countdown starts when the question was asked, so a question that appears while the
     * setting is on never waits longer than five minutes.
     *
     * [onDeadline] publishes the end time for the card, or null while no countdown runs.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun watch(
        askedAt: Long,
        enabled: Flow<Boolean>,
        open: Flow<Boolean>,
        onDeadline: (Long?) -> Unit,
        onExpired: () -> Unit,
        clock: () -> Long = System::currentTimeMillis,
        delayMs: Long = DELAY_MS,
    ) {
        var first = true
        // Null means the question is no longer waiting. It is the last state, and because it
        // reaches collectLatest it also cancels a countdown that is still running.
        combine(enabled, open) { on, stillOpen -> if (stillOpen) on else null }
            .distinctUntilChanged()
            .transformWhile { state -> emit(state); state != null }
            .collectLatest { on ->
                if (on == null) return@collectLatest
                val fresh = first
                first = false
                if (!on) {
                    onDeadline(null)
                    return@collectLatest
                }
                val deadline = (if (fresh) askedAt else clock()) + delayMs
                onDeadline(deadline)
                delay((deadline - clock()).coerceAtLeast(0))
                onExpired()
            }
    }

    /** Counts down as `m:ss` for the card. */
    fun remaining(deadline: Long, now: Long): String {
        val seconds = ((deadline - now).coerceAtLeast(0) + 999) / 1000
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }
}
