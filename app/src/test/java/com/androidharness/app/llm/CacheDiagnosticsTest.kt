package com.androidharness.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheDiagnosticsTest {

    @Test
    fun `system firstDiff collapses heading so no prompt text persists`() {
        assertEquals("system", CacheDiagnostics.sanitizeFirstDiff("system§Saved memory"))
        assertEquals("systemCount(3->4)", CacheDiagnostics.sanitizeFirstDiff("system§(section-count 3->4)"))
    }

    @Test
    fun `known labels survive, unknown text becomes null`() {
        assertEquals("firstRequest", CacheDiagnostics.sanitizeFirstDiff("firstRequest"))
        assertEquals("firstRequestRestart", CacheDiagnostics.sanitizeFirstDiff("firstRequestRestart"))
        assertEquals("firstRequestProviderSwitch", CacheDiagnostics.sanitizeFirstDiff("firstRequestProviderSwitch"))
        assertEquals("firstRequestNewChat", CacheDiagnostics.sanitizeFirstDiff("firstRequestNewChat"))
        assertEquals("none", CacheDiagnostics.sanitizeFirstDiff("none"))
        assertEquals("tools", CacheDiagnostics.sanitizeFirstDiff("tools"))
        assertEquals("msg[12](USER(tail))", CacheDiagnostics.sanitizeFirstDiff("msg[12](USER(tail))"))
        assertEquals("msg[3](TOOL)", CacheDiagnostics.sanitizeFirstDiff("msg[3](TOOL)"))
        assertEquals("msgCount(4->9)", CacheDiagnostics.sanitizeFirstDiff("msgCount(4->9)"))
        assertEquals("append", CacheDiagnostics.sanitizeFirstDiff("append"))
        assertEquals("toolsAppend", CacheDiagnostics.sanitizeFirstDiff("toolsAppend"))
        assertEquals("compaction", CacheDiagnostics.sanitizeFirstDiff("compaction"))
        for (label in CacheDiagnostics.COMPACTION_LABELS) {
            assertEquals(label, CacheDiagnostics.sanitizeFirstDiff(label))
        }
        assertEquals("shrink", CacheDiagnostics.sanitizeFirstDiff("shrink"))
        assertEquals("imageEvicted", CacheDiagnostics.sanitizeFirstDiff("imageEvicted"))
        assertNull(CacheDiagnostics.sanitizeFirstDiff("user typed a secret here"))
        assertNull(CacheDiagnostics.sanitizeFirstDiff("msg[1](USER) extra"))
        assertNull(CacheDiagnostics.sanitizeFirstDiff(null))
    }

    @Test
    fun `sanitized drops non-allowlisted protocol class and attempt`() {
        val diag = CacheDiagnostics(
            protocol = "https://evil.example/v1",
            cacheClass = "my secret class",
            firstDiff = "system§Private heading",
            outputPrice = -1.0,
            downgradeLevel = 99,
            attemptKind = "whatever",
        ).sanitized()
        assertNull(diag.protocol)
        assertNull(diag.cacheClass)
        assertEquals("system", diag.firstDiff)
        assertNull(diag.outputPrice)
        assertEquals(3, diag.downgradeLevel)
        assertNull(diag.attemptKind)
    }

    @Test
    fun `sanitized keeps valid diagnostics`() {
        val diag = CacheDiagnostics(
            protocol = "OPENAI_COMPAT",
            cacheClass = "subagent",
            firstDiff = "msg[40](USER)",
            outputPrice = 0.35,
            downgradeLevel = 1,
            attemptKind = "retry",
        ).sanitized()
        assertEquals("OPENAI_COMPAT", diag.protocol)
        assertEquals("subagent", diag.cacheClass)
        assertEquals("msg[40](USER)", diag.firstDiff)
        assertEquals(0.35, diag.outputPrice!!, 0.0)
        assertEquals(1, diag.downgradeLevel)
        assertEquals("retry", diag.attemptKind)
    }

    @Test
    fun `enriched numeric components survive sanitizing`() {
        assertEquals("system[2]", CacheDiagnostics.sanitizeFirstDiff("system[2]"))
        assertEquals("systemCount(3->4)", CacheDiagnostics.sanitizeFirstDiff("systemCount(3->4)"))
        assertEquals("tools[0]", CacheDiagnostics.sanitizeFirstDiff("tools[0]"))
        assertEquals("toolsAppend(4->7)", CacheDiagnostics.sanitizeFirstDiff("toolsAppend(4->7)"))
        assertEquals("msgCount(9->4)", CacheDiagnostics.sanitizeFirstDiff("msgCount(9->4)"))
        assertEquals("append(+3)", CacheDiagnostics.sanitizeFirstDiff("append(+3)"))
        assertEquals("params", CacheDiagnostics.sanitizeFirstDiff("params"))
        assertEquals("key", CacheDiagnostics.sanitizeFirstDiff("key"))
        assertEquals("strip", CacheDiagnostics.sanitizeFirstDiff("strip"))
        // Legacy raw system forms collapse without leaking the heading,
        // and the legacy section-count form keeps its numbers.
        assertEquals("system", CacheDiagnostics.sanitizeFirstDiff("system§Saved memory"))
        assertEquals("systemCount(3->4)",
            CacheDiagnostics.sanitizeFirstDiff("system§(section-count 3->4)"))
    }

    @Test
    fun `composite labels keep wrapper and underlying diff capped at six`() {
        assertEquals("compaction+msg[0](SYSTEM)+msgCount(3->2)",
            CacheDiagnostics.sanitizeFirstDiff("compaction+msg[0](SYSTEM)+msgCount(3->2)"))
        // The '+' inside append(+n) is not a separator.
        assertEquals("firstRequestRestart+append(+2)+params",
            CacheDiagnostics.sanitizeFirstDiff("firstRequestRestart+append(+2)+params"))
        assertEquals(listOf("firstRequestRestart", "append(+2)", "params"),
            CacheDiagnostics.firstDiffComponents("firstRequestRestart+append(+2)+params"))
        assertEquals(listOf("msg[3](USER(tail))", "key"),
            CacheDiagnostics.firstDiffComponents("msg[3](USER(tail))+key"))
        // At most six components, in order, duplicates dropped.
        assertEquals("system[1]+tools[2]+msg[3](USER)+key+strip+params",
            CacheDiagnostics.sanitizeFirstDiff(
                "system[1]+tools[2]+msg[3](USER)+key+strip+params+system[1]"))
        // A raw or heading component drops out; its truthful neighbors stay.
        assertEquals("system+tools[1]",
            CacheDiagnostics.sanitizeFirstDiff("system§Private heading+tools[1]"))
        assertEquals("tools[1]",
            CacheDiagnostics.sanitizeFirstDiff("user typed a secret+tools[1]"))
        assertNull(CacheDiagnostics.sanitizeFirstDiff("secret+also secret"))
        assertEquals(emptyList<String>(), CacheDiagnostics.firstDiffComponents(null))
        assertEquals(emptyList<String>(), CacheDiagnostics.firstDiffComponents("  "))
    }

    @Test
    fun `request hashes keep only bounded hex`() {
        val hashes = CacheDiagnostics.RequestHashes(
            paramsHash = "a".repeat(16),
            keyHash = "raw-session-id",
            stripHash = "B".repeat(16),
        ).sanitized()
        assertEquals("a".repeat(16), hashes.paramsHash)
        assertEquals("", hashes.keyHash)
        assertEquals("", hashes.stripHash)
        assertEquals(CacheDiagnostics.RequestHashes(), CacheDiagnostics.RequestHashes())
    }

    @Test
    fun `prefix hash covers the full frozen system and nothing else`() {
        val head = "x".repeat(20_000)
        // Differing only past the old 16,384-char cap must not collide:
        // two such systems are different routing classes.
        assertTrue(CacheDiagnostics.prefixHash(head + "a") != CacheDiagnostics.prefixHash(head + "b"))
        assertEquals(CacheDiagnostics.prefixHash(head), CacheDiagnostics.prefixHash(head))
        assertEquals(64, CacheDiagnostics.prefixHash("system").length)
        // Tool names are not an input at all, so deferred loading,
        // loop-guard filtering, and vision filtering cannot re-route
        // the Meta key; only a system change can.
        assertTrue(CacheDiagnostics.prefixHash("system a") != CacheDiagnostics.prefixHash("system b"))
    }

    @Test
    fun `attempt kind classification`() {
        assertEquals("first", CacheDiagnostics.attemptKind(1))
        assertEquals("retry", CacheDiagnostics.attemptKind(2))
        assertEquals("fallback", CacheDiagnostics.attemptKind(3, fallbackHop = true))
    }

    @Test
    fun `meta output prices exact models only`() {
        assertEquals(4.25, ModelsDev.metaCachePrices("muse-spark-1.3", 100)!!.output!!, 0.0)
        assertEquals(0.35, ModelsDev.metaCachePrices("muse-ember-1.1", 400_000)!!.output!!, 0.0)
        assertEquals(0.50, ModelsDev.metaCachePrices("muse-ember-1.0", 100_000)!!.output!!, 0.0)
        assertEquals(1.50, ModelsDev.metaCachePrices("muse-ember-1.0", 300_000)!!.output!!, 0.0)
        assertEquals(20.00, ModelsDev.metaCachePrices("muse-wonder-1.0", 100)!!.output!!, 0.0)
        assertNull(ModelsDev.metaCachePrices("muse-spark-9.9", 100))
    }

    @Test
    fun `migration 29 to 30 is additive only`() {
        val statements = mutableListOf<String>()
        val db = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args[0] as String
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as androidx.sqlite.db.SupportSQLiteDatabase
        val migration = com.androidharness.app.data.db.AppDatabase.MIGRATION_29_30
        assertEquals(29, migration.startVersion)
        assertEquals(30, migration.endVersion)
        migration.migrate(db)
        assertEquals(7, statements.size)
        assertTrue(statements.all {
            it.startsWith("ALTER TABLE usage_events ADD COLUMN") ||
                it.startsWith("CREATE INDEX IF NOT EXISTS index_usage_events_protocol_cacheClass_createdAt")
        })
        assertTrue(statements.none {
            it.contains("DROP") || it.contains("DELETE") || it.contains("UPDATE")
        })
        // Every persisted diagnostics column is added exactly once.
        for (column in listOf("protocol", "cacheClass", "firstDiff", "outputPrice", "downgradeLevel", "attemptKind")) {
            assertEquals(1, statements.count { it.contains("ADD COLUMN $column ") })
        }
    }

    @Test
    fun `identity detail sanitizer rejects raw text urls ids and keys`() {
        val raw = "system=same;history=append(+5);retention=sent;" +
            "idleMin=37;keepaliveState=scheduled;keepaliveLastHit=100.0;" +
            "keepaliveLastCost=0.0011;system=secret prompt;" +
            "headers=https://api.meta.ai/v1;keyIdentity=sk-secret;" +
            "routingKey=session-id;unknownField=same"
        assertEquals(
            "system=same;history=append(+5);retention=sent;idleMin=37;" +
                "keepaliveState=scheduled;keepaliveLastHit=100.0;" +
                "keepaliveLastCost=0.0011",
            CacheDiagnostics.sanitizeIdentityDetail(raw))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail("prompt text only"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(null))
        // New divergence classes and keepalive overdue survive sanitizing.
        assertEquals(
            "divergenceClass=routingChanged;keepaliveOverdueMin=36;" +
                "keepaliveState=scheduled",
            CacheDiagnostics.sanitizeIdentityDetail(
                "divergenceClass=routingChanged;keepaliveOverdueMin=36;" +
                    "keepaliveState=scheduled"))
    }

    @Test
    fun `keepalive phase gap repopulation and spend diagnostics survive sanitizing`() {
        // Producer shapes: phase label, scheduled vs actual gap
        // minutes, repopulated flag/count, forward spend at %.6f
        // and cap fraction at %.3f. The 6- and 3-fraction-digit
        // decimals must survive verbatim, not drop whole.
        val detail = "keepalivePhase=protect;keepaliveScheduledGapMin=55;" +
            "keepaliveActualGapMin=57;keepaliveRepopulated=1;" +
            "keepaliveRepopulations=2;keepaliveForwardSpentUsd=0.000000;" +
            "keepaliveCapFraction=0.250"
        assertEquals(detail, CacheDiagnostics.sanitizeIdentityDetail(detail))
        // Other phases, the -1 unknown-gap sentinel, and nonzero
        // spend/fraction at the same precisions survive too.
        assertEquals(
            "keepalivePhase=dense;keepaliveScheduledGapMin=-1;" +
                "keepaliveActualGapMin=-1;keepaliveRepopulated=0;" +
                "keepaliveRepopulations=0;" +
                "keepaliveForwardSpentUsd=12.345678;keepaliveCapFraction=1.000",
            CacheDiagnostics.sanitizeIdentityDetail(
                "keepalivePhase=dense;keepaliveScheduledGapMin=-1;" +
                    "keepaliveActualGapMin=-1;keepaliveRepopulated=0;" +
                    "keepaliveRepopulations=0;" +
                    "keepaliveForwardSpentUsd=12.345678;" +
                    "keepaliveCapFraction=1.000"))
        assertEquals(
            "keepalivePhase=ladder",
            CacheDiagnostics.sanitizeIdentityDetail("keepalivePhase=ladder"))
        // Pre-existing decimal precisions still survive under the
        // widened bounded arm (1 and 4 fraction digits).
        assertEquals(
            "keepaliveLastHit=100.0;keepaliveLastCost=0.0011",
            CacheDiagnostics.sanitizeIdentityDetail(
                "keepaliveLastHit=100.0;keepaliveLastCost=0.0011"))
    }

    @Test
    fun `hostile keepalive diagnostic values drop whole`() {
        // Raw text, URLs, hyphenated secrets, suffixed numbers, and
        // decimals past the bounded arm (7 fraction digits, 4
        // integer digits, signed) never persist; the truthful
        // neighbor field stays.
        assertEquals(
            "system=same",
            CacheDiagnostics.sanitizeIdentityDetail(
                "system=same;keepalivePhase=protect now;" +
                    "keepaliveScheduledGapMin=55min;" +
                    "keepaliveActualGapMin=https://api.meta.ai/v1;" +
                    "keepaliveRepopulated=sk-secret;" +
                    "keepaliveRepopulations=two words;" +
                    "keepaliveForwardSpentUsd=0.0000000;" +
                    "keepaliveCapFraction=-0.250"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "keepaliveForwardSpentUsd=1000.000000"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "keepaliveCapFraction=0.2500000"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "keepalivePhase=secret prompt here"))
    }

    @Test
    fun `long stop reason and pending names survive verbatim, secret drops`() {
        // Device row: the stop token was cut at 48 chars
        // ("...ErrorCodeNullMessageM") and the pending-names list
        // ended mid-name ("shell,sh") under the old take(1200).
        val stop = "pingFailedNotRetriedHttp400ErrorCodeNullMessage" +
            "TheModelReturnedAnEmptyResponseBodyWithNoUsage" +
            "AndNoFinishReasonAfterThePrefixWasSentAgain"
        assertTrue(stop.length > 48)
        val names = (1..80).joinToString(",") { "tool_name_$it" } +
            ",shell,shell_run"
        val identity = CacheDiagnostics.sanitizeIdentityDetail(
            "system=same;keepalivePriorStop=$stop;keepaliveStop=$stop;" +
                "toolSchemaFrozenPending=82;" +
                "toolSchemaFrozenPendingNames=$names")!!
        assertTrue(identity, identity.contains("keepalivePriorStop=$stop"))
        assertTrue(identity, identity.contains("keepaliveStop=$stop"))
        assertTrue(identity, identity.endsWith(
            "toolSchemaFrozenPendingNames=$names"))
        // The combined identity is well past the old 1200-char cut
        // and nothing in it was truncated mid-value.
        assertTrue(identity.length > 1200)
        // A secret-shaped stop value drops the field whole, even
        // when short enough for the generic camel bound, and a
        // hyphenated key never survives any field.
        assertEquals(
            "system=same",
            CacheDiagnostics.sanitizeIdentityDetail(
                "system=same;keepalivePriorStop=" +
                    "pingFailedSk1234567890abcdef1234567890"))
        assertEquals(
            "system=same",
            CacheDiagnostics.sanitizeIdentityDetail(
                "system=same;keepaliveStop=sk1234567890ab"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "keepalivePriorStop=failed sk-secret-value here"))
    }

    @Test
    fun `systemKeyChanged field list survives sanitizing, free text does not`() {
        assertEquals(
            "system=changed;systemKeyChanged=settingsHash,conversationHash",
            CacheDiagnostics.sanitizeIdentityDetail(
                "system=changed;systemKeyChanged=settingsHash,conversationHash"))
        assertEquals(
            "systemKeyChanged=initial",
            CacheDiagnostics.sanitizeIdentityDetail("systemKeyChanged=initial"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "systemKeyChanged=be terse please"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "systemKeyChanged=settingsHash,/home/user/secret"))
        // Volatile fold-adoption fields and rebuild tokens survive.
        assertEquals(
            "systemKeyChanged=bodiesHash,templateVersion,worldBookSystemHash",
            CacheDiagnostics.sanitizeIdentityDetail(
                "systemKeyChanged=bodiesHash,templateVersion,worldBookSystemHash"))
        assertEquals(
            "systemKeyChanged=foldAdoption",
            CacheDiagnostics.sanitizeIdentityDetail("systemKeyChanged=foldAdoption"))
        assertEquals(
            "systemKeyChanged=entryMissing",
            CacheDiagnostics.sanitizeIdentityDetail("systemKeyChanged=entryMissing"))
    }

    @Test
    fun `subagent routing evidence survives sanitizing`() {
        assertEquals(
            "subagentRoute=legacyShared;subagentIter=1;" +
                "subagentHead=h0123abcdef45;subagentShard=h89abcdef;" +
                "subagentTools=h4567abcdef89;subagentBurst60s=17",
            CacheDiagnostics.sanitizeIdentityDetail(
                "subagentRoute=legacyShared;subagentIter=1;" +
                    "subagentHead=h0123abcdef45;subagentShard=h89abcdef;" +
                    "subagentTools=h4567abcdef89;subagentBurst60s=17"))
        // A raw session id or call id can never ride these fields.
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "subagentShard=call-123e4567-e89b"))
    }

    @Test
    fun `pending tool schema detail count equals full names shown nine of nine`() {
        // Device report: count 9 over the eight names bg_list,
        // file_history, file_info, file_restore, intent_handlers,
        // remember, shell, shell_background. The producer capped the
        // names at eight (take(8), and the sanitizer regex allowed
        // eight) while the count kept the true total. With a ninth
        // pending schema the detail must now carry all nine full
        // names under the count of nine, and survive sanitizing
        // verbatim instead of dropping or cutting the names field.
        val pending = listOf(
            "bg_list", "file_history", "file_info", "file_restore",
            "intent_handlers", "remember", "shell", "shell_background",
            "todo_write")
        val detail = CacheDiagnostics.pendingToolSchemaDetail(pending)
        assertEquals(
            "toolSchemaFrozenPending=9;toolSchemaFrozenPendingNames=" +
                pending.joinToString(","),
            detail)
        assertEquals(detail, CacheDiagnostics.sanitizeIdentityDetail(detail))
        // Duplicates and blanks never inflate the count, and shell
        // versus shell_background are distinct names, not a double
        // count of one tool.
        assertEquals(
            detail,
            CacheDiagnostics.pendingToolSchemaDetail(
                pending + listOf("shell", " shell_background ", "")))
        assertNull(CacheDiagnostics.pendingToolSchemaDetail(emptyList()))
        assertNull(CacheDiagnostics.pendingToolSchemaDetail(listOf("", " ")))
    }

    @Test
    fun `pending tool schema detail caps by whole names with exact remainder`() {
        // Past the name cap the remainder is recorded, never cut
        // mid-name: count 40 = 32 full names shown + 8 more.
        val pending = (1..40).map { "tool_$it" }
        val detail = CacheDiagnostics.pendingToolSchemaDetail(pending)!!
        assertEquals(
            "toolSchemaFrozenPending=40;toolSchemaFrozenPendingNames=" +
                pending.take(32).joinToString(",") +
                ";toolSchemaFrozenPendingMore=8",
            detail)
        assertEquals(detail, CacheDiagnostics.sanitizeIdentityDetail(detail))
        // A name that is not a bounded tool-name token is counted in
        // the remainder instead of poisoning the whole names field.
        assertEquals(
            "toolSchemaFrozenPending=3;toolSchemaFrozenPendingNames=" +
                "shell,Workspaces;toolSchemaFrozenPendingMore=1",
            CacheDiagnostics.pendingToolSchemaDetail(
                listOf("shell", "plugin.tool", "Workspaces")))
    }

    @Test
    fun `identity sanitizer never cuts a field or name in half`() {
        // Long identity (base fields plus keepalive detail ahead of
        // the pending names) used to hit the 1200-char cap inside
        // the names list, persisting a partial last name such as
        // "shell,sh". The full names field now survives past 1200.
        val pending = listOf(
            "bg_list", "file_history", "file_info", "file_restore",
            "intent_handlers", "remember", "shell", "shell_background",
            "todo_write")
        val detail = CacheDiagnostics.pendingToolSchemaDetail(pending)!!
        val numeric = listOf(
            "idleMin", "lastMainAgeMin", "processAgeMin",
            "idleSinceLastTouchMin", "keepalivePings",
            "keepaliveLastAgeMin", "keepaliveNextMin", "keepaliveChats",
            "keepaliveQueuedAgeMin", "keepaliveQueuedChats",
            "keepaliveStoppedAgeMin", "keepaliveIntervalMin",
            "keepaliveFullHitStreak", "keepaliveOverdueMin",
            "keepaliveLastMainAgeMin", "stallMs", "stallRetry",
            "prefixFloorChars", "msgTailDistance", "keySlot",
            "subagentIter", "subagentBurst60s",
        ).joinToString(";") { "$it=123456789" }
        val padded = listOf(
            "system=same", "tools=same", "history=append(+123456)",
            "tail=same", "images=same", "params=same", "routingKey=same",
            "strip=same", "wire=same", "endpoint=same", "model=same",
            "headers=same", "headersOrder=same", "safety=same",
            "fieldOrder=same", "keyIdentity=same", "retention=sent",
            "appVersion=123456789->123456790", "telemetryEvent=return",
            "divergenceClass=localMutation", "requestClass=main",
            "keepaliveState=stopped",
            "keepaliveStop=exactPrefixUnavailableAfterProcessRestart12345",
            "keepalivePriorStop=exactPrefixUnavailableAfterProcessRestart12345",
            "subagentHead=h0123456789abcdef0123456789abcdef0123456789abcd",
            "subagentShard=h0123456789abcdef0123456789abcdef0123456789abcd",
            "subagentTools=h0123456789abcdef0123456789abcdef0123456789abcd",
            numeric,
        ).joinToString(";")
        assertTrue(padded.length > 1200)
        val sanitized = CacheDiagnostics.sanitizeIdentityDetail(
            "$padded;$detail;toolFreeze=disk")!!
        assertTrue(sanitized, sanitized.length > 1200)
        for (field in detail.split(";")) {
            assertTrue(sanitized, field in sanitized.split(";"))
        }
        assertTrue(sanitized, sanitized.contains("shell,shell_background,todo_write"))
        // Overflow drops whole fields: every surviving segment is a
        // complete input field and the total stays bounded.
        val manyNames = CacheDiagnostics.pendingToolSchemaDetail(
            (1..32).map { "pending_tool_name_number_$it" })!!
        val overflowRaw = "$padded;$manyNames;" +
            "systemKeyChanged=isChat,cavemanInstalled,cavemanIntensity," +
            "cavemanWenyan,pinnedInstructions,repoMapEnabled," +
            "memoryAllowed,workspaceDisplayPath,searchDepth," +
            "imageFrequency,conversationHash,settingsHash," +
            "agentContextEnabled,enabledSkillNames,skillCatalogHash," +
            "projectConfigHash,worldBookSystemHash,bodiesHash," +
            "templateVersion"
        val overflow = CacheDiagnostics.sanitizeIdentityDetail(overflowRaw)!!
        assertTrue(overflow.length <= 6400)
        val inputFields = overflowRaw.split(";").toSet()
        assertTrue(overflow, overflow.split(";").all { it in inputFields })
    }

    @Test
    fun `migration 31 to 32 adds only cache identity`() {
        val statements = mutableListOf<String>()
        val db = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args[0] as String
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as androidx.sqlite.db.SupportSQLiteDatabase
        val migration = com.androidharness.app.data.db.AppDatabase.MIGRATION_31_32
        assertEquals(31, migration.startVersion)
        assertEquals(32, migration.endVersion)
        migration.migrate(db)
        assertEquals(listOf("ALTER TABLE usage_events ADD COLUMN cacheIdentity TEXT"), statements)
    }

    @Test
    fun `shared tail adjacent predicate bounds device shapes`() {
        // Device case 1: msg[312](TOOL) of 319->322 at 96.53% hit.
        assertEquals(7, CacheDiagnostics.tailDistance(319, 312))
        assertTrue(CacheDiagnostics.isTailAdjacentCandidate(312, 319, 322))
        assertTrue(CacheDiagnostics.isTailAdjacentHistory(
            312, 319, 322, cachedTokens = 371_060, inputTokens = 384_386))
        // Device case 2: msg[341](TOOL) of 350->354 at 98.6% hit,
        // 6,128 of 437,348 uncached (1.4% share), distance 9.
        assertEquals(9, CacheDiagnostics.tailDistance(350, 341))
        assertTrue(CacheDiagnostics.isTailAdjacentHistory(
            341, 350, 354, cachedTokens = 431_220, inputTokens = 437_348))
        // Wide distance with a material uncached share never qualifies.
        assertFalse(CacheDiagnostics.isTailAdjacentHistory(
            341, 350, 354, cachedTokens = 400_000, inputTokens = 437_348))
        // Deep mutation, shrinking count, and low hit never qualify.
        assertFalse(CacheDiagnostics.isTailAdjacentCandidate(100, 319, 322))
        assertFalse(CacheDiagnostics.isTailAdjacentHistory(
            312, 319, 318, cachedTokens = 371_060, inputTokens = 384_386))
        assertFalse(CacheDiagnostics.isTailAdjacentHistory(
            312, 319, 322, cachedTokens = 100_000, inputTokens = 384_386))
        // Narrow window needs only 90% hit; wide needs 95% + share.
        assertTrue(CacheDiagnostics.isTailAdjacentHistory(
            312, 319, 322, cachedTokens = 90, inputTokens = 100))
        assertFalse(CacheDiagnostics.isTailAdjacentHistory(
            341, 350, 354, cachedTokens = 94, inputTokens = 100))
        // New identity fields survive sanitizing; raw values do not.
        assertEquals(
            "fieldOrder=changed;metadataUserId=notSent;tailAdjacentCandidate=1",
            CacheDiagnostics.sanitizeIdentityDetail(
                "fieldOrder=changed;metadataUserId=notSent;" +
                    "tailAdjacentCandidate=1;fieldOrder=sk-secret"))
    }
    @Test
    fun `keepalive diagnostic fields survive identity allowlist`() {
        val fields = listOf(
            "keepaliveLastInputTokens=783016",
            "keepaliveLastCachedTokens=783016",
            "keepaliveLastDeduped=0",
            "keepaliveLastPingAppVersion=196",
            "keepaliveLastPrefixChars=1234567",
            "keepaliveLastPrefixHash=0123456789abcdef",
            "keepalivePrefixExact=1",
            "keepaliveFirstDiffOffset=-1",
            "keepaliveMismatchBucket=none",
            "keepalivePendingSchemaCount=-1",
            "keepaliveToolsHash=fedcba9876543210",
            "keepaliveLastPingStartedAt=1798450000000",
            "keepaliveLastPingFinishedAt=1798450001000",
            "keepaliveProviderRequestId=unavailable",
        )
        val sanitized = CacheDiagnostics(
            identityDetail = fields.joinToString(";")).sanitized()
        assertEquals(fields.joinToString(";"), sanitized.identityDetail)
    }
    @Test
    fun `full 64 hex hashes survive diagnostics and mismatched pairs drop`() {
        val full = "a".repeat(64)
        val detail = "systemHashFull=$full;aggregateHashFull=${"b".repeat(64)};" +
            "compactionExact=0;compactionGateChanged=params,routing;" +
            "compactionGateUnknown=history,headers"
        assertEquals(detail, CacheDiagnostics.sanitizeIdentityDetail(detail))
        // 63/65 hex and non-hex full values never survive.
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "systemHashFull=${"a".repeat(63)}"))
        assertNull(CacheDiagnostics.sanitizeIdentityDetail(
            "systemHashFull=${"a".repeat(65)}"))
        // RequestHashes: full beside truncated, prefix-checked.
        val hashes = CacheDiagnostics.RequestHashes(
            paramsHash = "a".repeat(16), paramsHashFull = full,
            keyHash = "c".repeat(16), keyHashFull = "d".repeat(64),
            paramsNormalizedHash = "e".repeat(16),
            paramsNormalizedHashFull = "e".repeat(64),
        ).sanitized()
        assertEquals(full, hashes.paramsHashFull)
        // Mismatched pair drops the full value to unknown.
        assertEquals("", hashes.keyHashFull)
        assertEquals("e".repeat(64), hashes.paramsNormalizedHashFull)
        // New warm identity label and gate components are allowlisted.
        assertEquals("compactionWarmIdentityChanged+params+headers",
            CacheDiagnostics.sanitizeFirstDiff(
                "compactionWarmIdentityChanged+params+headers"))
    }
}
