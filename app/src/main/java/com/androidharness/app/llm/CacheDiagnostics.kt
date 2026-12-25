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
    /** Composite changed-element label vs the previous request, labels only. */
    val firstDiff: String? = null,
    /** Output list price USD per 1M tokens at request time; null if unknown. */
    val outputPrice: Double? = null,
    /** Effective cache-field strip level: 0 none, 1 no cache lifetime, 2 no key, 3 no summary. */
    val downgradeLevel: Int = 0,
    /** first, retry, or fallback: how this send relates to the turn's first send. */
    val attemptKind: String? = null,
    /**
     * Bounded same/changed/unknown identity proof versus the last sent
     * main request, plus idle and keepalive timing. Semicolon fields from
     * a fixed vocabulary only; see [sanitizeIdentityDetail].
     */
    val identityDetail: String? = null,
) {
    /**
     * Hash-only identity of the request parameters, the effective cache
     * routing key, and the effective cache-field strip level. Each value
     * is a truncated SHA-256 hex digest (see
     * [PromptCachePolicy.diagnosticHashes]); the raw session id, cache
     * key, temperature, and every other input stay out of storage. An
     * empty value means unknown (a legacy snapshot or a caller that did
     * not supply hashes) and must suppress that component of a diff
     * rather than inventing a change against a known value.
     */
    data class RequestHashes(
        val paramsHash: String = "",
        val keyHash: String = "",
        val stripHash: String = "",
        /**
         * Hash of the safety identity actually sent (Meta
         * safety_identifier, Anthropic metadata.user_id), or of the
         * absent sentinel where the wire sends none. Empty only on
         * legacy snapshots. Without this a changed per-install secret
         * (keystore reset, credential-migration failure, per-process
         * fallback) changed the wire while identity read all-same.
         */
        val safetyHash: String = "",
        /**
         * Hash of the wire's field-ORDER template: canonical
         * top-level order and nested wrapper construction order for
         * every field the builder can emit, tool schemas represented
         * only by the deep-sort rule. Request shape (which optional
         * fields are present, tool set, schema properties) never
         * enters it; those diff under params/strip/tools/system.
         * 24 hex chars; the pre-alignment 16-hex whole-shape format
         * reads unknown against it, never a false change. Empty only
         * on legacy snapshots. Without this a serializer reorder
         * changed every wire byte after the first moved field while
         * identity read all-same.
         */
        val fieldOrderHash: String = "",
        /**
         * Hash of metadata.user_id actually sent on the Anthropic
         * wire (the same per-install safety value, named for the
         * field that carries it), or of the absent sentinel where
         * that wire/origin sends none. Empty only on legacy
         * snapshots.
         */
        val metadataUserIdHash: String = "",
    ) {
        /** Only bounded lowercase hex survives; anything else reads as unknown. */
        fun sanitized(): RequestHashes = RequestHashes(
            paramsHash = paramsHash.takeIf { HASH.matches(it) }.orEmpty(),
            keyHash = keyHash.takeIf { HASH.matches(it) }.orEmpty(),
            stripHash = stripHash.takeIf { HASH.matches(it) }.orEmpty(),
            safetyHash = safetyHash.takeIf { HASH.matches(it) }.orEmpty(),
            fieldOrderHash = fieldOrderHash.takeIf { HASH.matches(it) }.orEmpty(),
            metadataUserIdHash =
                metadataUserIdHash.takeIf { HASH.matches(it) }.orEmpty(),
        )

        companion object {
            private val HASH = Regex("[0-9a-f]{16,64}")
        }
    }

    fun sanitized(): CacheDiagnostics = CacheDiagnostics(
        protocol = protocol?.takeIf { it in PROTOCOLS },
        cacheClass = cacheClass?.lowercase()?.takeIf { it in CACHE_CLASSES },
        firstDiff = sanitizeFirstDiff(firstDiff),
        outputPrice = outputPrice?.takeIf { it.isFinite() && it >= 0 },
        downgradeLevel = downgradeLevel.coerceIn(0, 3),
        attemptKind = attemptKind?.takeIf { it in ATTEMPT_KINDS },
        identityDetail = sanitizeIdentityDetail(identityDetail),
    )

    companion object {
        val PROTOCOLS = ProviderType.entries.map { it.name }.toSet()
        val CACHE_CLASSES = setOf(
            "main", "code", "chat", "compaction", "live", "aside", "title",
            "improve", "automation", "subagent", "memory", "planning",
            "execution", "assistant", "vision", "audio", "web_search", "tool_calls", "keepalive", "hook", "probe",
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
            "none", "system", "tools", "toolsAppend", "append", "msgCount",
            "params", "key", "strip",
        ) + CHANGE_LABELS + COMPACTION_LABELS

        /** Most components a composite firstDiff label may carry. */
        const val MAX_FIRST_DIFF_COMPONENTS = 6

        private val MSG_DIFF = Regex("""msg\[(\d{1,6})](?:\((USER|ASSISTANT|SYSTEM|TOOL)(\(tail\))?\))?""")
        private val SYSTEM_DIFF = Regex("""system\[(\d{1,6})]""")
        private val SYSTEM_COUNT = Regex("""systemCount\((\d{1,6})->(\d{1,6})\)""")
        // Legacy raw form embedded the heading: system§(section-count 3->4).
        private val SYSTEM_COUNT_LEGACY = Regex("""system§\(section-count (\d{1,6})->(\d{1,6})\)""")
        private val TOOLS_DIFF = Regex("""tools\[(\d{1,6})]""")
        private val TOOLS_APPEND = Regex("""toolsAppend\((\d{1,6})->(\d{1,6})\)""")
        private val MSG_COUNT = Regex("""msgCount\((\d{1,6})->(\d{1,6})\)""")
        private val APPEND = Regex("""append\(\+(\d{1,6})\)""")
        private val RESPONSES_DEDUPE = Regex(
            """responsesDedupe\((\d{1,6}),(-?\d{1,6})\)""")
        private val IMAGE_EVICT = Regex(
            """imageEvict\((count|bytes|relief|budget|policy|heap|soft|replay),""" +
                """(\d{1,12}),(\d{1,6}),(\d{1,6}),(\d{1,12}),(\d{1,12}),""" +
                """(\d{1,6}),(-?\d{1,6}),([01])\)""")

        /**
         * Splits a composite label on '+' separators that sit outside
         * parentheses, so append(+2) and msg[3](USER(tail)) stay whole.
         * Unbalanced parentheses simply keep the rest in one component,
         * which the allowlist then rejects.
         */
        private fun splitComponents(raw: String): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var start = 0
            for (i in raw.indices) {
                when (raw[i]) {
                    '(' -> depth++
                    ')' -> if (depth > 0) depth--
                    '+' -> if (depth == 0) {
                        parts += raw.substring(start, i)
                        start = i + 1
                    }
                }
            }
            parts += raw.substring(start)
            return parts
        }

        /** One allowlisted component, or null. Headings and raw text never survive. */
        private fun sanitizeComponent(raw: String): String? = when {
            raw in FIRST_REQUEST_LABELS || raw in DIFF_LABELS -> raw
            SYSTEM_DIFF.matches(raw) -> raw
            SYSTEM_COUNT.matches(raw) -> raw
            SYSTEM_COUNT_LEGACY.matches(raw) -> {
                val match = SYSTEM_COUNT_LEGACY.matchEntire(raw)!!
                "systemCount(${match.groupValues[1]}->${match.groupValues[2]})"
            }
            // Any other system§<heading> form collapses to plain "system":
            // the heading is prompt text and must never persist.
            raw.startsWith("system§") -> "system"
            TOOLS_DIFF.matches(raw) -> raw
            TOOLS_APPEND.matches(raw) -> raw
            MSG_DIFF.matches(raw) -> raw
            // Numeric counts are preserved, not collapsed: how far the
            // history shrank or grew is the diagnostic.
            MSG_COUNT.matches(raw) -> raw
            APPEND.matches(raw) -> raw
            IMAGE_EVICT.matches(raw) -> raw
            RESPONSES_DEDUPE.matches(raw) -> raw
            else -> null
        }

        /**
         * Sanitized components of a (possibly composite) firstDiff label,
         * in order, deduplicated, capped at [MAX_FIRST_DIFF_COMPONENTS].
         * Unrecognized components drop out instead of poisoning the whole
         * label, so one raw or legacy fragment cannot erase the truthful
         * components beside it. Empty when nothing is allowlisted.
         */
        fun firstDiffComponents(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return splitComponents(raw.trim())
                .mapNotNull { sanitizeComponent(it.trim()) }
                .distinct()
                .take(MAX_FIRST_DIFF_COMPONENTS)
        }

        /**
         * Reduces a CachePrefixLogger firstDiff to a storage-safe label.
         * Composite labels join up to six allowlisted components with
         * '+', for example "compaction+msg[0](SYSTEM)+msgCount(3->2)" or
         * "firstRequestRestart+append(+2)". The legacy system form embeds
         * a prompt heading ("system§Saved memory"), so it collapses to
         * plain "system"; numeric forms keep only indexes and counts.
         * Anything unrecognized becomes null, never raw text.
         */
        fun sanitizeFirstDiff(raw: String?): String? =
            firstDiffComponents(raw).takeIf { it.isNotEmpty() }?.joinToString("+")

        /**
         * True when a firstDiff label carries a component the allowlist
         * does not recognize (a future label, or a raw legacy fragment).
         * The component itself never survives sanitizing; callers name
         * it "unknown" instead of inventing a history change for it.
         */
        fun firstDiffHasUnknown(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            return splitComponents(raw.trim())
                .any { sanitizeComponent(it.trim()) == null }
        }

        /** Caller change label component, including numeric image eviction detail. */
        fun isChangeLabel(component: String): Boolean =
            component in CHANGE_LABELS || IMAGE_EVICT.matches(component)

        /**
         * Full frozen-system hash for diagnostics/identity: the whole
         * system prompt, raw and in order, and nothing else. Routing no
         * longer uses this -- PromptCachePolicy.routingHeadHash scopes
         * the Meta prompt_cache_key to the stable system head, because a
         * full-system routing hash re-routed every tail rebuild (catalog,
         * memory, repo map) away from the backend holding the unchanged
         * head. Two systems differing only past the head now deliberately
         * share one routing class; that is the shared prefix Meta's
         * guidance says to key on. No session id, user text, or message
         * content enters this hash.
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

        /**
         * Tail-adjacent history divergence: the single shared
         * predicate for CachePrefixLogger (which emits the distance
         * and candidate flag at prepare time, before usage exists)
         * and CacheUsage (which applies the hit/share bound once
         * usage lands). The two used to encode the window separately
         * — logger distance only, usage constants private — so the
         * bound could drift between the row that records a mutation
         * and the report that classifies it.
         *
         * Shape: first differing message within the recent tail of
         * the previous history beside append growth. The bound is
         * the re-billed share, not message count alone: within the
         * last [TAIL_ADJACENT_MESSAGES] at a 90%+ hit, or within
         * [TAIL_ADJACENT_MESSAGES_WIDE] at a 95%+ hit with the whole
         * uncached share at most 2% of input. Device shapes:
         * msg[312](TOOL) of 319->322 at 96.53% (distance 7) and
         * msg[341](TOOL) of 350->354 at 98.6%, 6,128 of 437,348
         * uncached (distance 9, 1.4% share). A deep mutation, a
         * shrinking count, a low hit, or a wide divergence with a
         * material uncached share never qualifies.
         */
        const val TAIL_ADJACENT_MESSAGES = 8
        const val TAIL_ADJACENT_MESSAGES_WIDE = 16

        /** Messages from the divergence to the previous tail; 1 is last. */
        fun tailDistance(previousCount: Int, index: Int): Int =
            previousCount - index

        /**
         * Distance/count shape only, decidable before usage: the
         * logger's candidate flag. [isTailAdjacentHistory] adds the
         * hit/share bound and is the classification of record.
         */
        fun isTailAdjacentCandidate(
            index: Int,
            previousCount: Int,
            currentCount: Int,
        ): Boolean = currentCount > previousCount &&
            tailDistance(previousCount, index) in 1..TAIL_ADJACENT_MESSAGES_WIDE

        fun isTailAdjacentHistory(
            index: Int,
            previousCount: Int,
            currentCount: Int,
            cachedTokens: Long,
            inputTokens: Long,
        ): Boolean {
            if (inputTokens <= 0 || cachedTokens * 100 < inputTokens * 90) {
                return false
            }
            if (!isTailAdjacentCandidate(index, previousCount, currentCount)) {
                return false
            }
            val distance = tailDistance(previousCount, index)
            val uncached = inputTokens - cachedTokens
            return distance in 1..TAIL_ADJACENT_MESSAGES ||
                (cachedTokens * 100 >= inputTokens * 95 &&
                    uncached * 50 <= inputTokens)
        }

        private val IDENTITY_FIELDS = setOf(
            "system", "tools", "history", "tail", "images", "params", "routingKey",
            "strip", "wire", "endpoint", "model", "headers", "headersOrder", "safety",
            "fieldOrder", "metadataUserId", "keyIdentity",
            "retention", "idleMin", "lastMainAgeMin", "processAgeMin",
            "telemetryEvent", "idleSinceLastTouchMin", "appVersionChanged",
            "appVersion", "keepaliveState", "keepalivePings", "keepaliveLastAgeMin",
            "keepaliveLastHit", "keepaliveLastCost", "keepaliveNextMin",
            "keepaliveStop", "keepalivePriorStop", "keepaliveChats", "keepaliveCoveredNow",
            "keepaliveQueued", "keepaliveQueuedAgeMin", "keepaliveQueuedChats",
            "keepaliveStopCap", "keepaliveStoppedAgeMin",
            "keepaliveIntervalMin", "keepaliveFullHitStreak",
            "keepaliveOverdueMin", "keepaliveLastMainAgeMin", "tailEffect",
            "stallKind", "stallMs", "stallRetry", "stallIdentity", "networkKind",
            "responsesDedupe", "msgMutation", "msgTailDistance",
            "tailAdjacentCandidate", "requestClass",
            "prefixFloorChars", "divergenceClass", "keySlot",
            "toolSchemaFrozenPending", "toolSchemaFrozenPendingNames",
            "toolSchemaPendingFold", "toolSchemaPendingFoldNames", "toolFreeze",
            "systemKeyChanged",
            // Subagent routing evidence: route taken (mainPrefix,
            // legacyShard pre-round-12, legacyShared after), iteration
            // within the spawn, shared-head and tools hashes, spawn
            // hash, and sends in the trailing 60s across same-session,
            // same-head spawns. Hashes/labels/counts only; verifies
            // the shared-key decision against burst rate.
            "subagentRoute", "subagentIter", "subagentHead",
            "subagentShard", "subagentTools", "subagentBurst60s",
        )
        private val IDENTITY_VALUE = Regex(
            "same|changed|unknown|append\\(\\+\\d{1,6}\\)|sent|notSent|" +
                "-?\\d{1,9}|\\d{1,3}\\.\\d|\\d{1,3}\\.\\d{4}|" +
                "[a-z][a-zA-Z0-9]{0,47}|\\d{1,9}->\\d{1,9}|" +
                "\\d{1,6}:[a-zA-Z]{1,32}:chars[\\d?]{1,9}->[\\d?]{1,9}:count\\d{1,6}->\\d{1,6}"
        )
        // Tool names may carry hyphens and underscores and arrive as a
        // bounded comma list. That shape is allowed for the pending-fold
        // names field only, never for key or routing identity fields,
        // where a hyphenated value could be a secret or a session id.
        private val TOOL_NAMES_VALUE = Regex(
            "[a-z][a-zA-Z0-9_-]{0,63}(,[a-z][a-zA-Z0-9_-]{0,63}){0,7}")
        // Rebuild attribution: comma list of known SystemKeyInputs
        // field names only (volatile included: fold adoption of a
        // deferred bodies/worldbook/template change must name it),
        // plus initial/unknownLegacy/foldAdoption/entryMissing.
        // Never values; explicit alternation, no free text survives.
        private const val SYSTEM_KEY_FIELD =
            "isChat|cavemanInstalled|cavemanIntensity|cavemanWenyan|pinnedInstructions|" +
                "repoMapEnabled|memoryAllowed|workspaceDisplayPath|searchDepth|" +
                "imageFrequency|conversationHash|settingsHash|agentContextEnabled|" +
                "enabledSkillNames|skillCatalogHash|projectConfigHash|" +
                "worldBookSystemHash|bodiesHash|templateVersion|" +
                "initial|unknownLegacy|foldAdoption|entryMissing"
        private val SYSTEM_KEY_FIELDS_VALUE = Regex(
            "($SYSTEM_KEY_FIELD)(,($SYSTEM_KEY_FIELD)){0,20}")

        /**
         * Identity detail is diagnostic proof, not free text. Only named
         * fields with bounded enum/numeric values survive, so a caller bug
         * cannot persist prompt text, a URL, a session id, or a key.
         */
        fun sanitizeIdentityDetail(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val fields = raw.split(';').mapNotNull { part ->
                val name = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                val valueOk = IDENTITY_VALUE.matches(value) ||
                    ((name == "toolSchemaFrozenPendingNames" || name == "toolSchemaPendingFoldNames") && TOOL_NAMES_VALUE.matches(value)) ||
                    (name == "systemKeyChanged" && SYSTEM_KEY_FIELDS_VALUE.matches(value))
                if (name in IDENTITY_FIELDS && valueOk) "$name=$value" else null
            }.distinctBy { it.substringBefore('=') }
            return fields.takeIf { it.isNotEmpty() }?.joinToString(";")?.take(1200)
        }

        /** Attempt classification from the debug attempt counter providers already stamp. */
        fun attemptKind(debugAttempt: Int, fallbackHop: Boolean = false): String = when {
            fallbackHop -> "fallback"
            debugAttempt > 1 -> "retry"
            else -> "first"
        }
    }
}
