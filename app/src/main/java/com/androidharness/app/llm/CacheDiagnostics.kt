package com.androidharness.app.llm

/**
 * Per-request cache diagnostics persisted on the usage row (DB v30).
 *
 * Every field is a bounded label or number from a fixed vocabulary. No
 * prompt text, message text, system headings, URLs, keys, or session ids
 * ever enter this record: [sanitized] re-derives each label from an
 * allowlist, so even a caller that hands over a raw firstDiff string
 * (which can embed a system-prompt heading) cannot leak prompt content
 * into storage.
 */
data class CacheDiagnostics(
    /** Wire protocol: a [ProviderType] name, e.g. OPENAI_COMPAT. */
    val protocol: String? = null,
    /** Prompt-cache function class: main, compaction, subagent, aside, ... */
    val cacheClass: String? = null,
    /** First prefix element that changed vs the previous request, label only. */
    val firstDiff: String? = null,
    /** Output list price USD per 1M tokens at request time; null if unknown. */
    val outputPrice: Double? = null,
    /** Meta cache-field downgrade level in effect: 0 none, 1 no retention, 2 no key. */
    val downgradeLevel: Int = 0,
    /** first, retry, or fallback: how this send relates to the turn's first send. */
    val attemptKind: String? = null,
) {
    fun sanitized(): CacheDiagnostics = CacheDiagnostics(
        protocol = protocol?.takeIf { it in PROTOCOLS },
        cacheClass = cacheClass?.lowercase()?.takeIf { it in CACHE_CLASSES },
        firstDiff = sanitizeFirstDiff(firstDiff),
        outputPrice = outputPrice?.takeIf { it.isFinite() && it >= 0 },
        downgradeLevel = downgradeLevel.coerceIn(0, 3),
        attemptKind = attemptKind?.takeIf { it in ATTEMPT_KINDS },
    )

    companion object {
        val PROTOCOLS = ProviderType.entries.map { it.name }.toSet()
        val CACHE_CLASSES = setOf(
            "main", "code", "chat", "compaction", "live", "aside", "title",
            "improve", "automation", "subagent", "memory", "planning",
            "execution", "assistant", "vision", "audio", "web_search", "tool_calls", "keepalive",
        )
        val ATTEMPT_KINDS = setOf("first", "retry", "fallback")
        val FIRST_REQUEST_LABELS = setOf(
            "firstRequest", "firstRequestNewChat", "firstRequestRestart",
            "firstRequestProviderSwitch", "firstRequestPrefixChanged", "firstRequestNoSnapshot",
        )

        /**
         * Caller-supplied explanations for a known early-history rewrite.
         * "compaction" labels the first main request after a fold. The
         * compaction request's own row carries one of [COMPACTION_LABELS],
         * because a warm summary replays the main prefix and a cold one
         * must say why it could not.
         */
        val CHANGE_LABELS = setOf("compaction", "shrink", "imageEvicted")

        /** Warm/cold truth for a compaction summary request row. */
        val COMPACTION_LABELS = setOf(
            "compactionWarm", "compactionWarmNoSnapshot",
            "compactionWarmPrefixChanged", "compactionColdDifferentModel",
            "compactionColdNoPrefix", "compactionColdTooLarge",
            "compactionColdWarmFailed", "compactionColdCompression",
        )

        /** Diff labels that describe a stable or knowingly rewritten prefix. */
        val DIFF_LABELS = setOf(
            "none", "tools", "toolsAppend", "append", "msgCount",
        ) + CHANGE_LABELS + COMPACTION_LABELS

        private val MSG_DIFF = Regex("""msg\[(\d{1,6})]\((USER|ASSISTANT|SYSTEM|TOOL)(\(tail\))?\)""")
        private val MSG_COUNT = Regex("""msgCount\(\d{1,6}->\d{1,6}\)""")

        /**
         * Reduces a CachePrefixLogger firstDiff to a storage-safe label.
         * The system form embeds a prompt heading ("system§Saved memory"),
         * so it collapses to plain "system"; message forms keep only the
         * index and role. Anything unrecognized becomes null, never raw text.
         */
        fun sanitizeFirstDiff(raw: String?): String? = when {
            raw == null -> null
            raw in FIRST_REQUEST_LABELS || raw in DIFF_LABELS -> raw
            raw.startsWith("system") -> "system"
            MSG_DIFF.matches(raw) -> raw
            MSG_COUNT.matches(raw) -> "msgCount"
            else -> null
        }

        /**
         * Meta prompt_cache_key routing hash (K5): the FULL frozen system
         * prompt, raw and in order, and nothing else.
         *
         * Tool names are deliberately excluded. Deferred-tool loading,
         * loop-guard filtering, and vision filtering all change the tool
         * list mid-turn; hashing names re-routed the key to a cold backend
         * exactly when the shared system-plus-history prefix was warmest.
         * The earlier 16,384-char head cap also let two systems that only
         * differ past the cap share one routing class. No session id, user
         * text, or message content enters this hash.
         *
         * This is the routing key only. The diagnostic snapshot hash in
         * CachePrefixLogger still hashes tools in wire order, names
         * included, because its job is the opposite one: detecting that
         * the bytes on the wire changed. Do not merge the two.
         */
        fun prefixHash(systemPrompt: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update("ah2-meta-prefix-v2".toByteArray(Charsets.UTF_8))
            digest.update(0)
            // Length prefix so no suffix of one system can alias another.
            digest.update(systemPrompt.length.toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(systemPrompt.toByteArray(Charsets.UTF_8))
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Attempt classification from the debug attempt counter providers already stamp. */
        fun attemptKind(debugAttempt: Int, fallbackHop: Boolean = false): String = when {
            fallbackHop -> "fallback"
            debugAttempt > 1 -> "retry"
            else -> "first"
        }
    }
}
