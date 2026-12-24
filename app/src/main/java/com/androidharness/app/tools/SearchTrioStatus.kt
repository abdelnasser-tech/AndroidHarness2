package com.androidharness.app.tools

/**
 * Readiness of the SEARCH RETRY RULE trio (Tavily + LangSearch + Marginalia)
 * for Settings, derived from the same facts the tool layer uses. A slot is
 * ready when its provider is on and one of these serves it, in order: an
 * enabled saved key ([SlotState.READY_WITH_KEY]), a shared key (Marginalia's
 * public key, [SlotState.READY_SHARED]), or a verified keyless fallback
 * ([SlotState.READY_KEYLESS] — Tavily search/extract answer without a key
 * while the public engines are on, and the tool layer runs that backend as
 * the Tavily slot's own provider, disclosed as "Tavily (keyless)").
 * LangSearch has no keyless path — verified 2026-12-24 to require a bearer
 * key on every path (REST and MCP); its free plan needs no card and carries
 * a daily allowance — so without a key its slot is [SlotState.NEEDS_KEY] and
 * the trio is never reported complete on a substitute. Pure logic, no I/O,
 * so the status shown before a search matches what a search would disclose.
 */
internal object SearchTrio {
    enum class SlotState { READY_WITH_KEY, READY_SHARED, READY_KEYLESS, NEEDS_KEY, OFF }

    data class Slot(val id: String, val state: SlotState) {
        val ready: Boolean
            get() = state == SlotState.READY_WITH_KEY || state == SlotState.READY_SHARED ||
                state == SlotState.READY_KEYLESS
    }

    data class Status(val slots: List<Slot>) {
        /** Every slot can be served by its own provider (keyed, shared, or keyless fallback). */
        val complete: Boolean get() = slots.all { it.ready }
        val missingIds: List<String> get() = slots.filterNot { it.ready }.map { it.id }
        val needsKeyIds: List<String> get() = slots.filter { it.state == SlotState.NEEDS_KEY }.map { it.id }
        val offIds: List<String> get() = slots.filter { it.state == SlotState.OFF }.map { it.id }
        /** Slots served keyless; complete-with-keyless is disclosed, never passed off as keyed. */
        val keylessIds: List<String> get() = slots.filter { it.state == SlotState.READY_KEYLESS }.map { it.id }
        fun slot(id: String): Slot? = slots.firstOrNull { it.id == id }
    }

    fun status(
        disabled: Set<String>,
        enabledKeyCounts: Map<String, Int>,
        keylessEnabled: Boolean = SearchProviders.KEYLESS !in disabled,
    ): Status =
        Status(SearchRetryRule.PROVIDER_IDS.map { id ->
            val info = SearchProviders.info(id)
            val state = when {
                id in disabled -> SlotState.OFF
                (enabledKeyCounts[id] ?: 0) > 0 -> SlotState.READY_WITH_KEY
                info?.sharedKey != null -> SlotState.READY_SHARED
                // The keyless fallback rides the public-engines switch: with
                // that off (or this provider off, handled above) there is no
                // keyless path and a saved key really is required.
                info?.keylessFallback == true && keylessEnabled &&
                    SearchProviders.KEYLESS !in disabled -> SlotState.READY_KEYLESS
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
