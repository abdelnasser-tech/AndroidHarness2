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
        downgradeLevel = downgradeLevel.coerceIn(0, 2),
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
            raw in FIRST_REQUEST_LABELS || raw == "none" || raw == "tools" -> raw
            raw.startsWith("system") -> "system"
            MSG_DIFF.matches(raw) -> raw
            MSG_COUNT.matches(raw) -> "msgCount"
            else -> null
        }

        /** Attempt classification from the debug attempt counter providers already stamp. */
        fun attemptKind(debugAttempt: Int, fallbackHop: Boolean = false): String = when {
            fallbackHop -> "fallback"
            debugAttempt > 1 -> "retry"
            else -> "first"
        }
    }
}
