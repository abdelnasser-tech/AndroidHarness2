package com.androidharness.app.tools

/**
 * Readiness of the SEARCH RETRY RULE trio (Tavily + LangSearch + Marginalia)
 * for Settings, derived from the same facts the tool layer uses: a slot is
 * ready when its provider is on and either an enabled key is saved or the
 * provider ships a shared key (Marginalia's public key). Tavily and
 * LangSearch have no shared/keyless slot here — LangSearch was verified
 * 2026-12-24 to require a bearer key on every path (REST and MCP); its free
 * plan needs no card and carries a daily allowance. Pure logic, no I/O, so
 * the status shown before a search matches what a search would disclose.
 */
internal object SearchTrio {
    enum class SlotState { READY_WITH_KEY, READY_SHARED, NEEDS_KEY, OFF }

    data class Slot(val id: String, val state: SlotState) {
        val ready: Boolean get() = state == SlotState.READY_WITH_KEY || state == SlotState.READY_SHARED
    }

    data class Status(val slots: List<Slot>) {
        val complete: Boolean get() = slots.all { it.ready }
        val missingIds: List<String> get() = slots.filterNot { it.ready }.map { it.id }
        val needsKeyIds: List<String> get() = slots.filter { it.state == SlotState.NEEDS_KEY }.map { it.id }
        val offIds: List<String> get() = slots.filter { it.state == SlotState.OFF }.map { it.id }
        fun slot(id: String): Slot? = slots.firstOrNull { it.id == id }
    }

    fun status(disabled: Set<String>, enabledKeyCounts: Map<String, Int>): Status =
        Status(SearchRetryRule.PROVIDER_IDS.map { id ->
            val state = when {
                id in disabled -> SlotState.OFF
                (enabledKeyCounts[id] ?: 0) > 0 -> SlotState.READY_WITH_KEY
                SearchProviders.info(id)?.sharedKey != null -> SlotState.READY_SHARED
                else -> SlotState.NEEDS_KEY
            }
            Slot(id, state)
        })
}

/**
 * Local paste checks for a search key, run before any test request so an
 * obvious paste mistake never burns provider quota (LangSearch's free plan
 * is a daily allowance). Deliberately format-agnostic: no provider key
 * format is assumed, only shapes that cannot be a key at all.
 */
internal object SearchKeyPaste {
    enum class Issue { BLANK, WRAPPED_IN_QUOTES, CONTAINS_SPACE_OR_BREAK, LOOKS_LIKE_URL_OR_EMAIL, TOO_SHORT }

    /** Shortest plausible provider key; real search keys are far longer. */
    const val MIN_LENGTH = 8

    fun issue(raw: String): Issue? {
        val value = raw.trim()
        return when {
            value.isEmpty() -> Issue.BLANK
            value.length >= 2 &&
                ((value.first() == '"' && value.last() == '"') || (value.first() == '\'' && value.last() == '\'')) ->
                Issue.WRAPPED_IN_QUOTES
            value.any { it.isWhitespace() || it.isISOControl() } -> Issue.CONTAINS_SPACE_OR_BREAK
            "://" in value || value.startsWith("www.", ignoreCase = true) ||
                ('@' in value && '.' in value.substringAfter('@')) -> Issue.LOOKS_LIKE_URL_OR_EMAIL
            value.length < MIN_LENGTH -> Issue.TOO_SHORT
            else -> null
        }
    }
}
