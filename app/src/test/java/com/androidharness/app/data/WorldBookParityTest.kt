package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldBookParityTest {
    private fun entry(
        id: String,
        keywords: List<String> = listOf(id),
        always: Boolean = false,
        content: String = "Content $id",
        enabled: Boolean = true,
        regex: Boolean = false,
        caseSensitive: Boolean = false,
        priority: Int = 50,
        scanDepth: Int = 0,
        target: WorldBook.InjectionTarget = WorldBook.InjectionTarget.USER,
        position: WorldBook.InjectionPosition = WorldBook.InjectionPosition.APPEND,
        depth: Int = 0,
        related: Set<String> = emptySet(),
        title: String = id,
    ) = WorldBook.Entry(
        id = id, title = title, keywords = keywords, always = always, content = content,
        groupId = "ungrouped", groupPath = "Ungrouped", related = related,
        enabled = enabled, regex = regex, caseSensitive = caseSensitive, priority = priority,
        scanDepth = scanDepth, injectionTarget = target, injectionPosition = position,
        injectionDepth = depth,
    )

    private fun book(vararg entries: WorldBook.Entry) =
        WorldBook.Book(groups = listOf(WorldBook.Group("ungrouped", "Ungrouped")),
            entries = entries.toList())

    @Test fun schemaRoundTripPreservesParityFieldsAndUnknown() {
        val parsed = WorldBook.parse("""
            {"groups":[{"id":"g","name":"G","entries":[{
              "id":"e1","title":"T","keywords":["k"],"always":true,"content":"C",
              "enabled":false,"regex":true,"case_sensitive":true,"priority":999,
              "scan_depth":3,"injection_target":"system","injection_position":"prepend",
              "injection_depth":2,"character_card_ids":["alice"],"custom_field":{"x":1}
            }]}]}
        """.trimIndent())
        val e = parsed.entries.single()
        assertFalse(e.enabled); assertTrue(e.regex); assertTrue(e.caseSensitive)
        assertEquals(999, e.priority); assertEquals(3, e.scanDepth)
        assertEquals(WorldBook.InjectionTarget.SYSTEM, e.injectionTarget)
        assertEquals(WorldBook.InjectionPosition.PREPEND, e.injectionPosition)
        assertEquals(2, e.injectionDepth)
        val reparsed = WorldBook.parse(WorldBook.serialize(parsed)).entries.single()
        assertEquals(e.copy(groupPath = reparsed.groupPath), reparsed)
        assertTrue(WorldBook.serialize(parsed).contains("custom_field"))
    }

    @Test fun operitAndSillyTavernAliasesImport() {
        val parsed = WorldBook.parse("""
            {"entries":[
              {"id":"a","name":"A","keys":["x"],"constant":true,"content":"A",
               "disable":true,"insertion_order":7,"scanDepth":2,"caseSensitive":true,
               "injectTarget":"assistant","injectPosition":"at_depth","depth":1},
              {"id":"b","title":"B","keywords":["y"],"alwaysActive":true,"content":"B",
               "priority":9,"characterCardId":"bob"}
            ]}
        """.trimIndent())
        val a = parsed.entries.first { it.id == "a" }
        assertTrue(a.always); assertFalse(a.enabled); assertEquals(7, a.priority)
        assertEquals(2, a.scanDepth); assertTrue(a.caseSensitive)
        assertEquals(WorldBook.InjectionTarget.ASSISTANT, a.injectionTarget)
        assertEquals(WorldBook.InjectionPosition.AT_DEPTH, a.injectionPosition)
        val b = parsed.entries.first { it.id == "b" }
        assertTrue(b.always); assertEquals(setOf("bob"), b.characterCardIds)
    }

    @Test fun disabledNeverSeedsOrArrivesRelated() {
        val b = book(
            entry("on", related = setOf("off")),
            entry("off", always = true, enabled = false),
        )
        val match = WorldBook.match(b, "on")
        assertEquals(listOf("on"), match.entries.map { it.id })
    }

    @Test fun regexCaseAndInvalidPatterns() {
        val b = book(
            entry("rx", keywords = listOf("drag.n"), regex = true),
            entry("cs", keywords = listOf("Dragon"), caseSensitive = true),
            entry("bad", keywords = listOf("([a-z"), regex = true),
            entry("evil", keywords = listOf("(a+)+$"), regex = true),
        )
        val match = WorldBook.match(b, "a dragon and aaaaaaaaaaaaaaaaaaaaaaaaaaaaaab")
        assertEquals(listOf("rx"), match.entries.map { it.id })
        assertTrue(match.reasons.getValue("rx").startsWith("regex:"))
        assertTrue(WorldBook.validateEntry(b.entries.first { it.id == "bad" }).isNotEmpty())
        assertTrue(WorldBook.validateEntry(b.entries.first { it.id == "evil" }).isNotEmpty())
        val cased = WorldBook.match(b, "Dragon")
        assertTrue(cased.entries.any { it.id == "cs" })
    }

    @Test fun scanDepthZeroCurrentOnlyAndNRecent() {
        val b = book(
            entry("deep", keywords = listOf("castle"), scanDepth = 3),
            entry("now", keywords = listOf("castle"), scanDepth = 0),
        )
        val texts = listOf("castle", "one", "two", "three")
        // castle is 4 messages back: outside scan 3 and outside current.
        assertTrue(WorldBook.match(b, texts).entries.isEmpty())
        val within = WorldBook.match(b, listOf("castle", "one", "two"))
        assertEquals(listOf("deep"), within.entries.map { it.id })
        val current = WorldBook.match(b, listOf("old", "castle"))
        assertEquals(setOf("deep", "now"), current.entries.map { it.id }.toSet())
    }

    @Test fun priorityOrdersAndCapDropsLowFirst() {
        val b = book(
            entry("low", always = true, priority = 1, content = "L".repeat(400)),
            entry("high", always = true, priority = 999, content = "H".repeat(400)),
        )
        val match = WorldBook.match(b, "hi", maxChars = 900)
        assertEquals("high", match.entries.first().id)
        assertTrue(match.tail.contains("H".repeat(100)))
        assertTrue(match.truncated)
    }

    @Test fun targetPositionMappingCacheSafety() {
        val b = book(
            entry("sysalways", always = true, target = WorldBook.InjectionTarget.SYSTEM,
                position = WorldBook.InjectionPosition.PREPEND),
            entry("sysdyn", keywords = listOf("go"), target = WorldBook.InjectionTarget.SYSTEM),
            entry("userpre", keywords = listOf("go"), position = WorldBook.InjectionPosition.PREPEND),
            entry("userapp", keywords = listOf("go")),
            entry("asst", keywords = listOf("go"), target = WorldBook.InjectionTarget.ASSISTANT,
                depth = 2),
            entry("atdepth", keywords = listOf("go"),
                position = WorldBook.InjectionPosition.AT_DEPTH, depth = 0),
        )
        val match = WorldBook.match(b, "go")
        assertTrue(match.frozenPrepend.contains("sysalways"))
        assertFalse(match.tail.contains("sysalways"))
        assertTrue(match.tail.contains("sysdyn"))
        assertTrue(match.tail.indexOf("userpre") < match.tail.indexOf("userapp"))
        assertEquals(2, match.ephemeral.size)
        assertTrue(match.ephemeral.any {
            it.target == WorldBook.InjectionTarget.ASSISTANT && it.depth == 2 &&
                it.text.contains("asst")
        })
        assertTrue(match.rendered.contains("[Frozen system prepend]"))
        assertTrue(match.rendered.contains("[Ephemeral assistant at depth 2]"))
    }

    @Test fun atDepthInsertionAnchoredToFixedMessage() {
        fun msg(text: String) = com.androidharness.app.core.ChatMessage(
            role = com.androidharness.app.core.Role.USER, text = text)
        val history = listOf(msg("m1"), msg("m2"), msg("m3"), msg("m4"))
        val ephemeral = listOf(
            WorldBook.EphemeralInjection(WorldBook.InjectionTarget.USER, 2, "deep"),
            WorldBook.EphemeralInjection(WorldBook.InjectionTarget.ASSISTANT, 0, "tailish"),
        )
        val first = WorldBook.insertEphemeral(history, ephemeral, msg("tail"), anchorSize = history.size)
        assertEquals(listOf("m1", "m2", "<harness-context>\ndeep\n</harness-context>", "m3", "m4",
            "<harness-context>\ntailish\n</harness-context>", "tail"), first.map { it.text })
        assertTrue(first[2].ephemeral)
        assertEquals(com.androidharness.app.core.Role.ASSISTANT, first[5].role)
        // Appending rounds never moves the insertion point, so the prefix
        // through the insertion stays byte-identical between rounds.
        val grown = history + msg("assistant") + msg("tool") + msg("assistant2")
        val second = WorldBook.insertEphemeral(grown, ephemeral, msg("tail"), anchorSize = history.size)
        assertEquals(first.map { it.text }.dropLast(1), second.map { it.text }.take(first.size - 1))
        // Authored depth beyond the cache guard clamps to the guard.
        val clamped = WorldBook.insertEphemeral(history, listOf(
            WorldBook.EphemeralInjection(WorldBook.InjectionTarget.USER, 50, "deep")),
            null, anchorSize = history.size)
        assertEquals(2, clamped.indexOfFirst { it.text.contains("deep") })
        // Compaction shrinking below the anchor clamps to the end.
        val shrunk = WorldBook.insertEphemeral(listOf(msg("summary")), ephemeral, null,
            anchorSize = history.size)
        assertEquals("summary", shrunk.first().text)
        assertEquals(3, shrunk.size)
    }

    @Test fun reservedBucketBudgetsSumWithinCapAndDoNotStarve() {
        val b = book(
            entry("frozen", always = true, priority = 1000, content = "F".repeat(5000),
                target = WorldBook.InjectionTarget.SYSTEM),
            entry("tail", keywords = listOf("go"), priority = 1, content = "T".repeat(5000)),
            entry("eph", keywords = listOf("go"), priority = 0, content = "E".repeat(5000),
                target = WorldBook.InjectionTarget.ASSISTANT, depth = 0),
        )
        val match = WorldBook.match(b, "go")
        // The high-priority frozen flood cannot consume the tail or
        // ephemeral reservations, and headers/markers are inside the cap.
        assertTrue(match.frozenAppend.length > 3000)
        assertTrue(match.tail.length > 2000)
        assertEquals(1, match.ephemeral.size)
        assertTrue(match.ephemeral.single().text.length > 1200)
        assertTrue(match.frozenAppend.length + match.tail.length +
            match.ephemeral.single().text.length <= WorldBook.MAX_INJECTION_CHARS)
        assertTrue(match.rendered.length <= WorldBook.MAX_INJECTION_CHARS)
        // Preview assembles whole sections; the last bucket is present
        // with its marker instead of being hard-cut at the cap.
        assertTrue(match.rendered.contains("[Ephemeral assistant at depth 0]"))
        assertTrue(match.rendered.endsWith("Worldbook truncated to fit the injection cap.]"))
        assertTrue(match.truncated)
    }

    @Test fun secondPassRedistributesUnusedReservation() {
        val b = book(
            entry("frozen", always = true, content = "small frozen",
                target = WorldBook.InjectionTarget.SYSTEM),
            entry("tail", keywords = listOf("go"), content = "T".repeat(20_000)),
        )
        val match = WorldBook.match(b, "go")
        assertTrue(match.frozenAppend.contains("small frozen"))
        // Tail grows far past its own reservation into the unused
        // frozen and ephemeral shares.
        assertTrue(match.tail.length > 6000)
        assertTrue(match.frozenAppend.length + match.tail.length <=
            WorldBook.MAX_INJECTION_CHARS)
        assertTrue(match.rendered.length <= WorldBook.MAX_INJECTION_CHARS)
    }

    @Test fun seedRedistributionKeepsRelatedBucketReservation() {
        val b = book(
            entry("tail", keywords = listOf("go"), content = "T".repeat(20_000),
                related = setOf("eph")),
            entry("eph", keywords = listOf("never"), content = "E".repeat(20_000),
                target = WorldBook.InjectionTarget.ASSISTANT),
        )
        val match = WorldBook.match(b, "go")
        assertTrue(match.reasons.getValue("eph").startsWith("related"))
        assertTrue(match.tail.length > 5000)
        assertEquals(1, match.ephemeral.size)
        assertTrue(match.ephemeral.single().text.length > 1200)
        assertTrue(match.tail.length + match.ephemeral.single().text.length <=
            WorldBook.MAX_INJECTION_CHARS)
        assertTrue(match.rendered.length <= WorldBook.MAX_INJECTION_CHARS)
    }

    @Test fun seedsAllocateBeforeRelatedRegardlessOfPriority() {
        val b = book(
            entry("seed", keywords = listOf("go"), priority = 1, content = "S".repeat(1000),
                related = setOf("rel")),
            entry("rel", keywords = listOf("never"), priority = 1000, content = "R".repeat(1000)),
        )
        val match = WorldBook.match(b, "go", maxChars = 1200)
        assertEquals(listOf("seed"), match.entries.map { it.id })
        assertTrue(match.tail.contains("S".repeat(500)))
        assertFalse(match.tail.contains("RRRR"))
        assertTrue(match.rendered.length <= 1200)
    }

    @Test fun tinyMidCutFragmentDroppedAndSmallerEntryFits() {
        val b = book(
            entry("first", keywords = listOf("go"), priority = 100, content = "F".repeat(650)),
            entry("big", keywords = listOf("go"), priority = 99, content = "B".repeat(1000)),
            entry("small", keywords = listOf("go"), priority = 98,
                content = "small-content-123456"),
        )
        val match = WorldBook.match(b, "go", maxChars = 1000)
        assertEquals(setOf("first", "small"), match.entries.map { it.id }.toSet())
        assertTrue(match.tail.contains("small-content-123456"))
        assertFalse(match.tail.contains("BBBB"))
        assertTrue(match.truncated)
        assertTrue(match.rendered.length <= 1000)
    }

    @Test fun completeSectionPaysNoMarkerAndTinyCapEmitsNothing() {
        val b = book(entry("tail", keywords = listOf("go"), content = "T".repeat(500)))
        val match = WorldBook.match(b, "go", maxChars = 716)
        assertFalse(match.truncated)
        assertTrue(match.tail.contains("T".repeat(500)))
        assertFalse(match.rendered.contains("Worldbook truncated"))
        assertTrue(match.rendered.length <= 716)

        val huge = book(entry("huge", keywords = listOf("go"), content = "H".repeat(5000)))
        val tiny = WorldBook.match(huge, "go", maxChars = 40)
        assertTrue(tiny.entries.isEmpty())
        assertEquals("", tiny.rendered)
        assertTrue(tiny.truncated)
    }

    @Test fun insertEphemeralNeverSplitsToolExchange() {
        fun call(id: String) = com.androidharness.app.core.ToolCallData(id, "tool", "{}")
        fun msg(
            text: String,
            role: com.androidharness.app.core.Role = com.androidharness.app.core.Role.USER,
            toolCalls: List<com.androidharness.app.core.ToolCallData> = emptyList(),
            toolCallId: String? = null,
        ) = com.androidharness.app.core.ChatMessage(
            role = role, text = text, toolCalls = toolCalls, toolCallId = toolCallId)
        fun injection(depth: Int, text: String) =
            WorldBook.EphemeralInjection(WorldBook.InjectionTarget.USER, depth, text)
        fun wrapped(text: String) = "<harness-context>\n$text\n</harness-context>"

        val history = listOf(
            msg("user"),
            msg("call", com.androidharness.app.core.Role.ASSISTANT,
                listOf(call("a"), call("b"))),
            msg("result-a", com.androidharness.app.core.Role.TOOL, toolCallId = "a"),
            msg("result-b", com.androidharness.app.core.Role.TOOL, toolCallId = "b"),
            msg("next"),
        )
        // Depth 2 would land between the two results; it moves before
        // the assistant tool call instead.
        val between = WorldBook.insertEphemeral(
            history, listOf(injection(2, "deep")), null, anchorSize = history.size)
        assertEquals(listOf("user", wrapped("deep"), "call", "result-a", "result-b", "next"),
            between.map { it.text })
        // Depth 1 lands after the results, before the next turn: kept.
        val after = WorldBook.insertEphemeral(
            history, listOf(injection(1, "shallow")), null, anchorSize = history.size)
        assertEquals(listOf("user", "call", "result-a", "result-b", wrapped("shallow"), "next"),
            after.map { it.text })

        // An incomplete exchange at the anchor end: insertion moves
        // before the pending call and stays there once results append,
        // so the prefix position never shifts between rounds.
        val pending = listOf(
            msg("user"),
            msg("call", com.androidharness.app.core.Role.ASSISTANT, listOf(call("a"))),
        )
        val first = WorldBook.insertEphemeral(
            pending, listOf(injection(0, "note")), null, anchorSize = pending.size)
        assertEquals(listOf("user", wrapped("note"), "call"), first.map { it.text })
        val grown = pending + msg("result-a", com.androidharness.app.core.Role.TOOL,
            toolCallId = "a") + msg("done", com.androidharness.app.core.Role.ASSISTANT)
        val second = WorldBook.insertEphemeral(
            grown, listOf(injection(0, "note")), null, anchorSize = pending.size)
        assertEquals(first.map { it.text }, second.map { it.text }.take(first.size))
        assertEquals(listOf("user", wrapped("note"), "call", "result-a", "done"),
            second.map { it.text })

        // Two depths adjusting to the same exchange start keep
        // deeper-first order.
        val both = WorldBook.insertEphemeral(
            history, listOf(injection(1, "shallow"), injection(2, "deep")),
            null, anchorSize = 4)
        assertEquals(
            listOf("user", wrapped("deep"), wrapped("shallow"), "call",
                "result-a", "result-b", "next"),
            both.map { it.text })

        // A subagent inner exchange inside the parent span resolves to
        // the parent call, not the inner one.
        val nested = listOf(
            msg("parent-call", com.androidharness.app.core.Role.ASSISTANT, listOf(call("p"))),
            msg("inner-call", com.androidharness.app.core.Role.ASSISTANT,
                listOf(call("i")), toolCallId = "p"),
            msg("inner-result", com.androidharness.app.core.Role.TOOL, toolCallId = "i"),
            msg("parent-result", com.androidharness.app.core.Role.TOOL, toolCallId = "p"),
            msg("next"),
        )
        val nestedOut = WorldBook.insertEphemeral(
            nested, listOf(injection(2, "note")), null, anchorSize = nested.size)
        assertEquals(wrapped("note"), nestedOut.first().text)
        assertEquals("parent-call", nestedOut[1].text)
    }

    @Test fun legacyDefaultsUnchanged() {
        val parsed = WorldBook.parse(
            """{"entries":[{"id":"x","title":"X","keywords":["x"],"content":"C"}]}""")
        val e = parsed.entries.single()
        assertTrue(e.enabled); assertFalse(e.regex); assertFalse(e.caseSensitive)
        assertEquals(WorldBook.DEFAULT_PRIORITY, e.priority)
        assertEquals(0, e.scanDepth)
        assertEquals(WorldBook.InjectionTarget.USER, e.injectionTarget)
        assertEquals(WorldBook.InjectionPosition.APPEND, e.injectionPosition)
        val match = WorldBook.match(parsed, "X")
        assertTrue(match.tail.contains("C"))
        assertEquals("", match.frozenAppend)
    }

    @Test fun templatesAndCharacterOptions() {
        assertTrue(WorldBook.TEMPLATES.any { it.id == "init_var_block" })
        assertTrue(WorldBook.TEMPLATES.any { it.content.contains("JSONPatch") })
        assertTrue(WorldBook.TEMPLATES.any { it.content.contains("format_message_variable") })
        val template = WorldBook.TEMPLATES.first()
        assertEquals("ab" + template.content + "cd",
            WorldBook.insertTemplate("abcd", 2, 2, template))
        assertTrue(WorldBook.insertTemplate("body", 0, 0, template).startsWith("body\n\n"))
        val b = WorldBook.Book(characterCards = mapOf("alice" to "Alice"))
        val options = WorldBook.characterOptions(b, mapOf("agent1" to "Agent One"),
            listOf("unknown-id"))
        assertEquals(setOf("alice", "agent1", "unknown-id"), options.map { it.first }.toSet())
        assertEquals("unknown-id", options.first { it.first == "unknown-id" }.second)
    }

    @Test fun longTitleMigratesToRealTitlePreservingOriginal() {
        // 4.1-70: titles are short real names. A doctrine heading title
        // migrates deterministically, original kept in extra, content
        // and keywords untouched, round trip stable.
        val longTitle = "ABSOLUTE COMPLIANCE ENFORCER " + "x".repeat(500)
        // parse() is faithful; migration renames on load/merge.
        val parsed = WorldBook.migrateNames(WorldBook.parse(
            """{"entries":[{"id":"t","title":"$longTitle","keywords":["k"],"content":"C"}]}"""))
        val entry = parsed.entries.single()
        assertTrue(entry.title.length <= WorldBook.MAX_NAME_CHARS)
        assertEquals("C", entry.content)
        assertEquals(listOf("k"), entry.keywords)
        val reparsed = WorldBook.parse(WorldBook.serialize(parsed)).entries.single()
        assertEquals(entry.title, reparsed.title)
        assertTrue(reparsed.extra.containsKey("original_title"))
    }

    @Test fun massExportImportPreservesParityFields() {
        val b = book(entry("e", always = true, enabled = false, priority = 999,
            target = WorldBook.InjectionTarget.SYSTEM))
        val exported = MassTransfer.exportWorldBook(b)
        val (applied, _) = MassTransfer.applyWorldBook(
            WorldBook.Book(), exported, MassImportMode.MERGE)
        val e = applied.entries.single()
        assertFalse(e.enabled); assertEquals(999, e.priority)
        assertEquals(WorldBook.InjectionTarget.SYSTEM, e.injectionTarget)
    }
}
