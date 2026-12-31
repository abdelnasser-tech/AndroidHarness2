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
        /**
         * Full 64-hex SHA-256 digests beside each truncated hash
         * above (the truncated value is a prefix of the full one).
         * Exact-identity gating compares these, never the truncated
         * forms: a 16-hex prefix match is not proof two requests
         * were identical. Empty on legacy snapshots, which read
         * unknown for exact gating instead of exact.
         */
        val paramsHashFull: String = "",
        val keyHashFull: String = "",
        val stripHashFull: String = "",
        val safetyHashFull: String = "",
        val fieldOrderHashFull: String = "",
        val metadataUserIdHashFull: String = "",
        /**
         * Params identity with deliberate generation deltas removed
         * (thinking level/effort/budget, output cap, reasoning
         * summary, force-thinking-off): temperature, routing class,
         * and retention only. A warm compaction summary runs
         * thinking-off with a fitted output cap by design, so the
         * exact params hash always differs from the main request;
         * this normalized hash is what exact gating compares, so a
         * temperature, routing-class, or retention change still
         * breaks exact while the designed deltas do not.
         */
        val paramsNormalizedHash: String = "",
        val paramsNormalizedHashFull: String = "",
    ) {
        /**
         * Only bounded lowercase hex survives; anything else reads
         * as unknown. A full hash survives only as exactly 64 hex
         * chars and, when its truncated sibling is present, only
         * when the truncated value is its prefix: a mismatched pair
         * is a caller bug and the full value drops to unknown
         * rather than proving exact against the wrong digest.
         */
        fun sanitized(): RequestHashes {
            fun truncated(value: String): String =
                value.takeIf { HASH.matches(it) }.orEmpty()
            fun full(value: String, sibling: String): String =
                value.takeIf {
                    FULL_HASH.matches(it) &&
                        (sibling.isEmpty() || it.startsWith(sibling))
                }.orEmpty()
            val params = truncated(paramsHash)
            val key = truncated(keyHash)
            val strip = truncated(stripHash)
            val safety = truncated(safetyHash)
            val fieldOrder = truncated(fieldOrderHash)
            val metadata = truncated(metadataUserIdHash)
            val normalized = truncated(paramsNormalizedHash)
            return RequestHashes(
                paramsHash = params,
                keyHash = key,
                stripHash = strip,
                safetyHash = safety,
                fieldOrderHash = fieldOrder,
                metadataUserIdHash = metadata,
                paramsHashFull = full(paramsHashFull, params),
                keyHashFull = full(keyHashFull, key),
                stripHashFull = full(stripHashFull, strip),
                safetyHashFull = full(safetyHashFull, safety),
                fieldOrderHashFull = full(fieldOrderHashFull, fieldOrder),
                metadataUserIdHashFull = full(metadataUserIdHashFull, metadata),
                paramsNormalizedHash = normalized,
                paramsNormalizedHashFull = full(paramsNormalizedHashFull, normalized),
            )
        }

        companion object {
            private val HASH = Regex("[0-9a-f]{16,64}")
            private val FULL_HASH = Regex("[0-9a-f]{64}")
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
            "compactionWarmPrefixChanged", "compactionWarmIdentityChanged",
            "compactionColdDifferentModel",
            "compactionColdNoPrefix", "compactionColdTooLarge",
            "compactionColdWarmFailed", "compactionColdCompression",
        )

        /** Diff labels that describe a stable or knowingly rewritten prefix. */
        val DIFF_LABELS = setOf(
            "none", "system", "tools", "toolsAppend", "append", "msgCount",
            "params", "key", "strip",
            // Exact-gate identity components beside a warm compaction
            // label: the prefix bytes matched but routing, wire,
            // endpoint, model, headers, safety, field order, or the
            // account key identity did not, so the replay was warm
            // without being proven exact.
            "routing", "wire", "endpoint", "model", "headers",
            "headersOrder", "safety", "fieldOrder", "keyIdentity",
            "metadataUserId", "history", "aggregate",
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

        // Full-hash fields add roughly 1.4k chars beside the base
        // identity and keepalive detail; the cap rises so whole
        // fields are not dropped for carrying the exact proof.
        private const val MAX_IDENTITY_DETAIL_CHARS = 6400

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
            "keepaliveArm",
            "keepaliveStopCap", "keepaliveStoppedAgeMin",
            // Captured provider error behind a ping-failure stop:
            // HTTP status, error type/code/param, and the sanitized
            // message as a bounded camel token (see
            // ProviderErrorCapture), so a cold return names the
            // provider reason instead of a 48-char truncation.
            "keepaliveStopHttp", "keepaliveStopErrorType",
            "keepaliveStopErrorCode", "keepaliveStopErrorParam",
            "keepaliveStopMessage",
            "keepaliveIntervalMin", "keepaliveFullHitStreak",
            "keepaliveOverdueMin", "keepaliveLastMainAgeMin",
            // Repopulation/forward-spend diagnostics (dense/ladder/
            // protect phase, scheduled vs actual gap, forward spend
            // and cap fraction). Diagnostic only: these names enter
            // identityDetail storage, never the wire or prompt.
            "keepalivePhase", "keepaliveScheduledGapMin",
            "keepaliveActualGapMin", "keepaliveRepopulated",
            "keepaliveRepopulations", "keepaliveForwardSpentUsd",
            "keepaliveGlobalSpentUsd", "keepaliveGlobalCapUsd",
            "keepaliveGlobalRetryMin",
            "keepaliveCapFraction", "tailEffect",
            "keepaliveLastInputTokens", "keepaliveLastCachedTokens",
            "keepaliveLastDeduped", "keepaliveLastPingAppVersion",
            "keepaliveLastPrefixChars", "keepaliveLastPrefixHash",
            "keepalivePrefixExact", "keepaliveFirstDiffOffset",
            "keepaliveMismatchBucket", "keepalivePendingSchemaCount",
            "keepaliveToolsHash", "keepaliveLastPingStartedAt",
            "keepalivePingRoutingKeyHash", "keepalivePingParamsHash",
            "keepalivePingParamsNormalizedHash", "keepalivePingEndpointHash",
            "keepaliveGapRule", "keepalivePhaseAtSend",
            "keepaliveIntervalBeforePingMin", "keepaliveConfiguredIntervalMin",
            "keepaliveLastPingFinishedAt", "keepaliveProviderRequestId",
            "stallKind", "stallMs", "stallRetry", "stallIdentity", "networkKind",
            "responsesDedupe", "msgMutation", "msgTailDistance",
            "tailAdjacentCandidate", "requestClass",
            "prefixFloorChars", "divergenceClass", "keySlot",
            "toolSchemaFrozenPending", "toolSchemaFrozenPendingNames",
            "toolSchemaFrozenPendingMore",
            "toolSchemaPendingFold", "toolSchemaPendingFoldNames", "toolFreeze",
            "systemKeyChanged",
            // Subagent routing evidence: route taken (mainPrefix,
            // legacyShard pre-round-12, legacyShared after), iteration
            // within the spawn, shared-head and tools hashes, spawn
            // hash, and sends in the trailing 60s across same-session,
            // same-head spawns. Hashes/labels/counts only; verifies
            // the shared-key decision against burst rate.
            // Full 64-hex component and aggregate hashes of the
            // current request, beside their truncated siblings in
            // the snapshot. Exact gating compares these; the
            // identityDetail same/changed states alone are only
            // truncated-hash proof.
            "systemHashFull", "toolsHashFull", "historyHashFull",
            "wireHistoryHashFull", "identityHashFull", "aggregateHashFull",
            "paramsHashFull", "paramsNormalizedHashFull", "routingKeyHashFull",
            "stripHashFull", "safetyHashFull", "fieldOrderHashFull",
            "metadataUserIdHashFull", "headersHashFull", "headersOrderHashFull",
            "wireHashFull", "endpointHashFull", "modelHashFull",
            "keyIdentityHashFull", "tailHashFull",
            // Compaction exact-gate verdict versus the last main
            // baseline: 1 only when every gated component proved
            // full-hash equality; changed/unknown name the rest.
            "compactionExact", "compactionGateChanged", "compactionGateUnknown",
            "subagentRoute", "subagentIter", "subagentHead",
            "subagentShard", "subagentTools", "subagentBurst60s",
        )
        // Camel tokens (keepalive stop reasons) may run to 96 chars:
        // the old 48-char bound cut a ping-failed HTTP 400 reason
        // off at the status code, hiding the provider detail after
        // it. Still a bounded label, never free text with separators.
        // Decimal arm is bounded at 3 integer and 6 fraction digits:
        // wide enough for keepaliveForwardSpentUsd (%.6f, e.g.
        // 0.000000) and keepaliveCapFraction (%.3f, e.g. 0.250),
        // which the old 1-or-4-fraction-digit arms dropped whole,
        // while overlong or signed decimals still fail closed.
        private val IDENTITY_VALUE = Regex(
            "same|changed|unknown|append\\(\\+\\d{1,6}\\)|sent|notSent|" +
                "-?\\d{1,9}|\\d{10,13}|[0-9a-f]{64}|[0-9a-f]{16}|\\d{1,3}\\.\\d{1,6}|" +
                "[a-z][a-zA-Z0-9]{0,95}|\\d{1,9}->\\d{1,9}|" +
                "\\d{1,6}:[a-zA-Z]{1,32}:chars[\\d?]{1,9}->[\\d?]{1,9}:count\\d{1,6}->\\d{1,6}"
        )
        /**
         * Longest keepalive stop-reason token that survives identity
         * sanitizing. The old 48-char cap (shared with the generic
         * camel-label bound below) cut the device stop reason at
         * "pingFailedNotRetriedHttp400ErrorCodeNullMessageM", hiding
         * the provider message the user needed to see. 512 chars holds
         * a full provider error sentence camelized, while still
         * bounding what one field can persist. The token producer
         * (keepaliveStopReasonToken) caps at this same value and
         * redacts secret-shaped substrings before camelizing.
         */
        const val MAX_STOP_REASON_CHARS = 512

        /**
         * Most pending tool-schema names recorded by name. The old
         * cap of 8 hid every name past the eighth; 256 covers the
         * whole tool catalog plus MCP tools, and the companion count
         * field still shows the true total if this ever binds.
         */
        const val MAX_PENDING_TOOL_NAMES = 256

        private val STOP_REASON_FIELDS =
            setOf("keepaliveStop", "keepalivePriorStop")
        private val STOP_REASON_VALUE = Regex(
            "[a-z][a-zA-Z0-9]{0,${MAX_STOP_REASON_CHARS - 1}}")
        // A secret that reached the sanitizer already camelized
        // (sk/pk/bearer/secret followed by a long digit-bearing
        // tail) drops the whole stop field instead of persisting.
        // The token producer redacts these earlier and keeps the
        // rest of the reason; this is the backstop for any caller
        // that bypasses it.
        private val SECRETISH_STOP_VALUE = Regex(
            "(?i)(sk|pk|bearer|secret)(?=[a-zA-Z0-9]{12,})" +
                "(?=[a-zA-Z0-9]*\\d)[a-zA-Z0-9]{12,}")
        // Tool names may carry hyphens and underscores and arrive as a
        // bounded comma list. That shape is allowed for the pending-fold
        // names field only, never for key or routing identity fields,
        // where a hyphenated value could be a secret or a session id.
        // The cap is [MAX_PENDING_TOOL_NAMES] names, matching
        // [pendingToolSchemaDetail]: the old 8-name cap here (and the
        // matching take(8) at the producer) silently dropped the ninth
        // name while the count field still said 9. Names past the cap
        // are accounted by toolSchemaFrozenPendingMore, never cut.
        private const val MAX_PENDING_NAMES_SHOWN = 32
        private val TOOL_NAME_VALUE = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
        private val TOOL_NAMES_VALUE = Regex(
            "[A-Za-z][A-Za-z0-9_-]{0,63}" +
                "(,[A-Za-z][A-Za-z0-9_-]{0,63}){0,${MAX_PENDING_TOOL_NAMES - 1}}")
        // Sanitized provider error message/param behind a keepalive
        // ping failure, camelized by the caller after secret
        // redaction (ProviderErrorCapture). Longer than the generic
        // 48-char token so the reason survives; still one bounded
        // alphanumeric token, no free text, spaces, or punctuation.
        private val STOP_ERROR_VALUE = Regex("[a-z0-9][a-zA-Z0-9]{0,239}")

        /**
         * Identity fields for tool-schema changes frozen out of a chat:
         * the distinct pending count, up to 32
         * full names, and, when any name is not shown (past the cap or
         * not a bounded tool-name token), the exact remainder as
         * toolSchemaFrozenPendingMore. Count always equals names shown
         * plus the remainder; no name is ever truncated mid-name and
         * duplicates or blanks never inflate the count. Diagnostics
         * only: the frozen attached tool list is untouched. Null when
         * nothing is pending.
         */
        fun pendingToolSchemaDetail(pending: List<String>): String? {
            val distinct = pending.map { it.trim() }
                .filter { it.isNotEmpty() }.distinct()
            if (distinct.isEmpty()) return null
            val shown = distinct.filter { TOOL_NAME_VALUE.matches(it) }
                .take(MAX_PENDING_NAMES_SHOWN)
            val more = distinct.size - shown.size
            return buildString {
                append("toolSchemaFrozenPending=").append(distinct.size)
                if (shown.isNotEmpty()) {
                    append(";toolSchemaFrozenPendingNames=")
                        .append(shown.joinToString(","))
                }
                if (more > 0) {
                    append(";toolSchemaFrozenPendingMore=").append(more)
                }
            }
        }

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

        // Compaction exact-gate component names, comma list from a
        // fixed vocabulary only (see CachePrefixLogger.exactGate).
        private const val GATE_COMPONENT =
            "system|tools|history|wireHistory|routing|key|keyIdentity|wire|" +
                "endpoint|model|headers|headersOrder|strip|safety|fieldOrder|" +
                "metadataUserId|params|aggregate|baseline"
        private val GATE_COMPONENTS_VALUE = Regex(
            "($GATE_COMPONENT)(,($GATE_COMPONENT)){0,20}")

        /**
         * Identity detail is diagnostic proof, not free text. Only named
         * fields with bounded enum/numeric values survive, plus the
         * keepalive stop-reason token (single camel token, see
         * [MAX_STOP_REASON_CHARS]) and the pending tool-name list, so
         * a caller bug cannot persist prompt text, a URL, a session
         * id, or a key. Values are kept verbatim or dropped whole,
         * never truncated mid-value.
         */
        fun sanitizeIdentityDetail(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val fields = raw.split(';').mapNotNull { part ->
                val name = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                val valueOk = (!name.endsWith("HashFull") || Regex("[0-9a-f]{64}").matches(value)) && !(name in STOP_REASON_FIELDS &&
                        SECRETISH_STOP_VALUE.containsMatchIn(value)) &&
                    (IDENTITY_VALUE.matches(value) ||
                    (name in STOP_REASON_FIELDS &&
                        STOP_REASON_VALUE.matches(value)) ||
                    ((name == "toolSchemaFrozenPendingNames" || name == "toolSchemaPendingFoldNames") && TOOL_NAMES_VALUE.matches(value)) ||
                    (name == "systemKeyChanged" && SYSTEM_KEY_FIELDS_VALUE.matches(value)) ||
                    ((name == "compactionGateChanged" ||
                        name == "compactionGateUnknown") &&
                        GATE_COMPONENTS_VALUE.matches(value)) ||
                    ((name == "keepaliveStopMessage" || name == "keepaliveStopErrorParam") &&
                        STOP_ERROR_VALUE.matches(value)))
                if (name in IDENTITY_FIELDS && valueOk) "$name=$value" else null
            }.distinctBy { it.substringBefore('=') }
            // Bound the persisted identity by whole fields only. The
            // old character cap cut the joined string mid-field, so a
            // long keepalive detail ahead of the pending-names field
            // left a partial last name ("shell,sh") that read as a
            // real tool. A field that does not fit is dropped whole;
            // the pending count field ahead of the names still records
            // the total, and renderers show the remainder as +N more.
            // The cap itself rises from 1200: base identity plus
            // keepalive detail plus full pending names legitimately
            // exceed it, which is how the names got cut in the first
            // place.
            val kept = mutableListOf<String>()
            var length = 0
            for (field in fields) {
                val added = field.length + if (kept.isEmpty()) 0 else 1
                if (length + added <= MAX_IDENTITY_DETAIL_CHARS) {
                    kept += field
                    length += added
                }
            }
            return kept.takeIf { it.isNotEmpty() }?.joinToString(";")
        }

        /** Attempt classification from the debug attempt counter providers already stamp. */
        fun attemptKind(debugAttempt: Int, fallbackHop: Boolean = false): String = when {
            fallbackHop -> "fallback"
            debugAttempt > 1 -> "retry"
            else -> "first"
        }
    }
}
