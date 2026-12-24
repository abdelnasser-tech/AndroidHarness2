package com.androidharness.app.data

import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic migration of doctrine-length worldbook titles to real
 * names: stored entries rename on load (saved back once), imported and
 * agent-created entries rename on upsert/merge, and nothing else about
 * an entry changes. Original titles survive in the non-injected
 * original_title extra field.
 */
class WorldBookNameMigrationTest {
    private val screenshotTitle =
        "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order: close the di"
    private val screenshotContent =
        "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE " +
            "(2026-11-11, user order: close the distance to Claude on app/fork work).\n\n" +
            "Use for every build, fork, patch."

    private fun entry(
        id: String,
        title: String,
        content: String = "Guards the gate and hoards gold.",
        groupId: String = WorldBook.UNGROUPED_ID,
        keywords: List<String> = listOf("dragon"),
        extra: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    ) = WorldBook.Entry(
        id = id, title = title, keywords = keywords, content = content,
        groupId = groupId, groupPath = "Ungrouped", extra = extra,
    )

    @Test fun generatorTable() {
        val cases = listOf(
            // The screenshot title: separator cut, shouting title-cased,
            // parenthetical aside and date dropped.
            Triple(screenshotTitle, "Guards the gate.", "Repo-First Coding Doctrine"),
            // With the screenshot content the longer form would still
            // copy the content opening, so it shrinks one word further.
            Triple(screenshotTitle, screenshotContent, "Repo-First Coding"),
            Triple("CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
                null, "Core Rules Doctrine"),
            // Activation phrase stripped, then the full 8-word budget kept.
            Triple("Always active user order close the distance to Claude on app fork work",
                "x", "Close the distance to Claude on app fork"),
            Triple("One two three four five six seven eight nine",
                "x", "One two three four five six seven eight"),
            Triple("Coding rules (2026-11-11)", "x", "Coding rules"),
            Triple("Coding rules (user order from November)", "x", "Coding rules"),
            Triple("Rules 2026-11-11", "x", "Rules"),
            Triple("IMPORTANT: NEVER PUSH WITHOUT TESTS EVER AGAIN PLEASE",
                "x", "Never Push Without Tests Ever Again Please"),
            // At most two all-caps words survive, acronyms first.
            Triple("NASA MCP JADX RULES ALWAYS ACTIVE LONG DOCTRINE TITLE HERE",
                "x", "NASA MCP Jadx Rules Always Active Long Doctrine"),
            // Shrinking never leaves a fragment ending ("... Build And"
            // and "Close the distance to" are not names).
            Triple("AH2 MCP JADX RULES FOR EVERY BUILD AND EVERY FORK PATCH EVER",
                "x", "AH2 MCP Jadx Rules For Every Build"),
            // A title copying the content opening shrinks below the
            // copy threshold instead of restating the first sentence.
            Triple("Close the distance to Claude on app work",
                "Close the distance to Claude on app work and keep going.",
                "Close the distance"),
            Triple("First line\nSecond line here", "x", "First line"),
            Triple("Tab\tseparated name", "x", "Tab separated name"),
            // Missing/unusable titles fall back to the content opening,
            // then to the generic fallback.
            Triple("", "# Dragon Hoard\n\nGold.", "Dragon"),
            Triple("12345", "# Dragon Hoard\n\nGold.", "Dragon"),
            Triple("", null, "Worldbook Entry"),
            Triple("   ", "", "Worldbook Entry"),
            // Already a real name: returned exactly as authored, even a
            // one-word name that merely starts the first sentence.
            Triple("New", "new content", "New"),
            // But a title exactly restating the whole content opening
            // is a copy, not a name, however short; nothing usable
            // remains, so the generic fallback applies.
            Triple("New", "new", "Worldbook Entry"),
            Triple("Mum's house rules", "x", "Mum's house rules"),
            Triple("Dragon (red) guards", "x", "Dragon (red) guards"),
        )
        for ((raw, content, expected) in cases) {
            val generated = WorldBook.generateRealName(raw, content)
            assertEquals("generateRealName($raw)", expected, generated)
            assertEquals(
                "generated name must be valid: $generated",
                emptyList<String>(), WorldBook.nameProblems(generated, content),
            )
            // Deterministic: same input, same output.
            assertEquals(generated, WorldBook.generateRealName(raw, content))
        }
    }

    @Test fun generatorCollisionsGetNumericSuffixes() {
        assertEquals(
            "Repo-First Coding Doctrine 2",
            WorldBook.generateRealName(
                screenshotTitle, "x", taken = setOf("Repo-First Coding Doctrine")),
        )
        assertEquals(
            "Repo-First Coding Doctrine 3",
            WorldBook.generateRealName(
                screenshotTitle, "x",
                taken = setOf("repo-first coding doctrine", "Repo-First Coding Doctrine 2")),
        )
        assertEquals(
            "Worldbook Entry 3",
            WorldBook.generateRealName(
                "", null, taken = setOf("Worldbook Entry", "Worldbook Entry 2")),
        )
        assertEquals(
            "Worldbook Group",
            WorldBook.generateRealName("", null, fallback = "Worldbook Group"),
        )
    }

    @Test fun migrateNamesPreservesEverythingButBadTitles() {
        val doctrine = entry("doctrine", screenshotTitle, screenshotContent)
            .copy(always = true, priority = 90, enabled = false,
                createdAt = "2026-11-11T00:00:00Z", updatedAt = "2026-11-12T00:00:00Z",
                injectionTarget = WorldBook.InjectionTarget.SYSTEM,
                injectionPosition = WorldBook.InjectionPosition.PREPEND)
        val valid = entry("dragon", "Dragon")
        val book = WorldBook.Book(
            groups = listOf(
                WorldBook.Group("core", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)"),
                WorldBook.Group(WorldBook.UNGROUPED_ID, "Ungrouped"),
            ),
            entries = listOf(doctrine.copy(groupId = "core", groupPath = "stale"), valid),
        )
        val migrated = WorldBook.migrateNames(book)
        // Order, ids, content, keywords, flags, placement, timestamps kept.
        assertEquals(listOf("doctrine", "dragon"), migrated.entries.map { it.id })
        val renamed = migrated.entries.first()
        assertEquals("Repo-First Coding", renamed.title)
        assertEquals(doctrine.content, renamed.content)
        assertEquals(doctrine.keywords, renamed.keywords)
        assertEquals(false, renamed.enabled)
        assertEquals(true, renamed.always)
        assertEquals(90, renamed.priority)
        assertEquals(doctrine.createdAt, renamed.createdAt)
        assertEquals(doctrine.updatedAt, renamed.updatedAt)
        assertEquals(WorldBook.InjectionTarget.SYSTEM, renamed.injectionTarget)
        assertEquals(WorldBook.InjectionPosition.PREPEND, renamed.injectionPosition)
        assertEquals("core", renamed.groupId)
        // Group renamed too, and the entry's group path follows.
        assertEquals("Core Rules Doctrine", migrated.groups.first().name)
        assertEquals("Core Rules Doctrine", renamed.groupPath)
        // Valid names untouched, no original recorded for them.
        assertEquals(valid, migrated.entries.last())
        assertEquals("Ungrouped", migrated.groups.last().name)
        assertTrue(migrated.groups.last().extra.isEmpty())
        // Originals preserved in non-injected extra fields.
        assertEquals(
            screenshotTitle,
            (renamed.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
        )
        assertEquals(
            "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
            (migrated.groups.first().extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        // Every migrated name passes validation.
        migrated.entries.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateEntry(it))
        }
        migrated.groups.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateGroup(it))
        }
        // Idempotent, and the first original wins.
        assertEquals(migrated, WorldBook.migrateNames(migrated))
        // Originals and new titles survive serialize/parse.
        val reparsed = WorldBook.parse(WorldBook.serialize(migrated))
        assertEquals("Repo-First Coding", reparsed.entries.first { it.id == "doctrine" }.title)
        assertEquals(
            screenshotTitle,
            (reparsed.entries.first { it.id == "doctrine" }
                .extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
        )
        assertEquals("Core Rules Doctrine", reparsed.groups.first { it.id == "core" }.name)
        assertTrue(
            (reparsed.groups.first { it.id == "core" }
                .extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive).contentOrNull != null)
    }

    @Test fun migrateNamesCollisionsAndValidDuplicates() {
        val book = WorldBook.Book(entries = listOf(
            entry("a", "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE", "one"),
            entry("b", "REPO-FIRST CODING DOCTRINE - ALWAYS ACTIVE", "two"),
            entry("c", "Repo-First Coding Doctrine", "three"),
            entry("d", "Dragon", "four"),
            entry("e", "Dragon", "five"),
        ))
        val migrated = WorldBook.migrateNames(book)
        // Generated names suffix around each other and the valid title;
        // pre-existing valid duplicates are the author's business.
        assertEquals(
            listOf("Repo-First Coding Doctrine 2", "Repo-First Coding Doctrine 3",
                "Repo-First Coding Doctrine", "Dragon", "Dragon"),
            migrated.entries.map { it.title },
        )
        assertEquals(migrated, WorldBook.migrateNames(migrated))
    }

    @Test fun upsertAndMergeGenerateNamesForProgrammaticEntries() {
        var book = WorldBook.upsertEntry(
            WorldBook.Book(), entry("agent", screenshotTitle, screenshotContent),
            now = "2026-12-23T00:00:00Z")
        assertEquals("Repo-First Coding", book.entries.single().title)
        assertEquals(
            screenshotTitle,
            (book.entries.single().extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        // A valid title upserts exactly as given (the editor path).
        book = WorldBook.upsertEntry(book, entry("human", "Mum's house rules"),
            now = "2026-12-23T00:00:00Z")
        assertEquals("Mum's house rules", book.entries.first { it.id == "human" }.title)
        assertTrue(book.entries.first { it.id == "human" }.extra.isEmpty())
        // Groups likewise.
        book = WorldBook.upsertGroup(
            book, WorldBook.Group("g", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11)"))
        assertEquals("Core Rules Doctrine", book.groups.first { it.id == "g" }.name)
        // Import merge renames imported entries and groups.
        val imported = WorldBook.parse(
            """{"version":2,"groups":[{"id":"imp","name":"IMPORTED DOCTRINE RULES - ALWAYS ACTIVE","entries":[
               {"id":"x","title":"$screenshotTitle","keywords":["code"],
                "content":"Use for every build."}]}]}""")
        val merged = WorldBook.merge(WorldBook.Book(), imported)
        assertEquals("Repo-First Coding Doctrine", merged.entries.single().title)
        assertEquals("Imported Doctrine Rules", merged.groups.single().name)
        assertEquals(emptyList<String>(), WorldBook.validateEntry(merged.entries.single()))
        // Mass-transfer replace migrates too.
        val (replaced, _) = MassTransfer.applyWorldBook(
            WorldBook.Book(),
            """{"entries":[{"id":"y","title":"$screenshotTitle","content":"Use it."}]}""",
            MassImportMode.REPLACE,
        )
        assertEquals("Repo-First Coding Doctrine", replaced.entries.single().title)
    }

    /**
     * Dec 23, 2026 device evidence: five migrated names a user rightly
     * called poor. Each entry below carries the poor generated title,
     * the preserved original, and the screenshot content/keywords;
     * re-migration must produce the descriptive name.
     */
    @Test fun poorGeneratedNamesRegenerateDescriptively() {
        fun migrated(id: String, poor: String, original: String,
                     keywords: List<String>, content: String) = entry(
            id, poor, content, keywords = keywords,
            extra = mapOf(WorldBook.ORIGINAL_TITLE_KEY to JsonPrimitive(original)),
        )
        val book = WorldBook.Book(entries = listOf(
            // Snake_case identifier collapsed to one word, tripped the
            // copy rule, and fell back to "Worldbook Entry".
            migrated(
                "mistake", "Worldbook Entry",
                "MISTAKE_LEARNING_AND_TOOL_PREVENTION (canonical all-in-one)",
                listOf("mistake", "error", "fail", "wrong", "incorrect",
                    "learn", "adapt", "fix", "correct", "you failed"),
                "MISTAKE_LEARNING_AND_TOOL_PREVENTION (canonical all-in-one: " +
                    "Part A protocol + Part B rules [1]-[52] + Part C habit + " +
                    "Stage4 hard-failure re-attempt + weekly self-audit; " +
                    "always active).\n\nPART A — ON ANY MISTAKE/ERROR: learn.",
            ),
            // "USER ORDER <date> <time> CDT:" cleaned to the time alone.
            migrated(
                "banana", "04:36 Cdt",
                "USER ORDER 2026-11-12 04:36 CDT: remove all custom performance work",
                listOf("Banana Native", "Eden", "banana_boost", "eden_boost",
                    "boost", "keeper", "performance", "remove"),
                "USER ORDER 2026-11-12 04:36 CDT: remove all custom " +
                    "performance work from BOTH Banana Native and Eden " +
                    "Optimized Nightly.\n\nREMOVED AND MUST REMAIN REMOVED: " +
                    "banana_boost daemon and eden_boost keeper.",
            ),
            // Generic priority label kept, descriptive clause dropped.
            migrated(
                "lookup", "High Priority",
                "⛔ HIGH PRIORITY — When any task depends on external reference data",
                listOf("organize", "categorize", "pages", "chapters",
                    "reference", "verify", "lookup", "TOC", "edition",
                    "version", "search before", "check first"),
                "⛔ HIGH PRIORITY — When any task depends on external " +
                    "reference data (textbook TOC, API specs, version " +
                    "numbers, page ranges, schema definitions, etc.), " +
                    "LOOK IT UP FIRST before acting. Never trust memory " +
                    "for factual reference data.",
            ),
            migrated(
                "address", "High Priority 2",
                "⛔ HIGH PRIORITY - BEFORE ANY RESPONSE: Address EVERY element",
                listOf("input", "message", "everything", "address",
                    "question", "demand", "ignore", "skip", "attachment",
                    "verify", "save", "done"),
                "⛔ HIGH PRIORITY - BEFORE ANY RESPONSE: Address EVERY " +
                    "element in the user's message. Answer every question " +
                    "AND fulfill every demand. Acknowledge ALL information, " +
                    "attachments, and pieces of input.",
            ),
            // Copy-rule shrinking left a possessive fragment.
            migrated(
                "images", "Whenever the user's",
                "WHENEVER the user's message contains an image attachment",
                listOf("Images", "Never", "Applies", "Screen", "Text",
                    "Screenshot", "Ubuntu", "Crop", "Report", "read_file",
                    "image.png"),
                "WHENEVER the user's message contains an image attachment " +
                    "(screenshot, photo, PNG/JPG, anything explicitly " +
                    "attached to the message): ALWAYS open and read it as " +
                    "part of addressing the input, before finalizing the " +
                    "response. Images carry information the text does not.",
            ),
        ))
        val out = WorldBook.migrateNames(book)
        assertEquals(
            listOf(
                "Mistake Learning Tool Prevention",
                "Remove Custom Performance Work",
                "Look Up Reference Data First",
                "Address Every Input Element",
                "Read Image Attachment",
            ),
            out.entries.map { it.title },
        )
        out.entries.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateEntry(it))
            assertTrue(!WorldBook.isPoorGeneratedName(it.title))
            // First original wins; content/keywords untouched.
            val before = book.entries.first { e -> e.id == it.id }
            assertEquals(before.content, it.content)
            assertEquals(before.keywords, it.keywords)
            assertEquals(
                (before.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
                (it.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive).contentOrNull,
            )
            assertEquals(
                it.title,
                (it.extra[WorldBook.GENERATED_TITLE_KEY] as JsonPrimitive).contentOrNull,
            )
        }
        // Idempotent: a second migration changes nothing.
        assertEquals(out, WorldBook.migrateNames(out))
        // Round trip keeps names and markers. Parse canonicalizes
        // entry order (entryOrder: priority, group path, id) and
        // materializes the Ungrouped group, so compare by id, not
        // list position or whole-book equality; migrating the
        // reparsed book must still be a byte-stable no-op.
        val reparsed = WorldBook.parse(WorldBook.serialize(out))
        assertEquals(
            out.entries.associate { it.id to it.title },
            reparsed.entries.associate { it.id to it.title },
        )
        assertEquals(
            out.entries.associate {
                it.id to (it.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                    .contentOrNull
            },
            reparsed.entries.associate {
                it.id to (it.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                    .contentOrNull
            },
        )
        assertEquals(
            out.entries.associate {
                it.id to (it.extra[WorldBook.GENERATED_TITLE_KEY] as JsonPrimitive)
                    .contentOrNull
            },
            reparsed.entries.associate {
                it.id to (it.extra[WorldBook.GENERATED_TITLE_KEY] as JsonPrimitive)
                    .contentOrNull
            },
        )
        assertEquals(reparsed, WorldBook.migrateNames(reparsed))
    }

    @Test fun authoredPoorButValidNamesAreNotSilentlyRenamed() {
        // No preserved original: migration did not generate these, so a
        // human's generic label and fallback-shaped title stay put.
        val book = WorldBook.Book(entries = listOf(
            entry("a", "High Priority", "Look it up first."),
            entry("b", "Worldbook Entry", "Guards the gate."),
            entry("c", "Something to Live For", "Guards the gate."),
        ))
        assertEquals(book, WorldBook.migrateNames(book))
        // A human renaming a migrated entry to a generic label is not
        // undone either: the generated marker no longer matches.
        val humanRenamed = entry(
            "d", "High Priority",
            "⛔ HIGH PRIORITY — When any task depends on external " +
                "reference data, LOOK IT UP FIRST before acting.",
            keywords = listOf("reference", "lookup"),
            extra = mapOf(
                WorldBook.ORIGINAL_TITLE_KEY to JsonPrimitive("⛔ HIGH PRIORITY — doctrine"),
                WorldBook.GENERATED_TITLE_KEY to JsonPrimitive("Look Up Reference Data First"),
            ),
        )
        val book2 = WorldBook.Book(entries = listOf(humanRenamed))
        assertEquals(book2, WorldBook.migrateNames(book2))
        // But time-only and fragment titles are invalid names whoever
        // wrote them, so migration renames them like doctrine titles.
        val invalid = WorldBook.Book(entries = listOf(
            entry("e", "04:36 Cdt",
                "USER ORDER 2026-11-12 04:36 CDT: remove all custom " +
                    "performance work from Banana Native.",
                keywords = listOf("Banana Native", "performance", "remove")),
            entry("f", "Whenever the user's",
                "WHENEVER the user's message contains an image " +
                    "attachment: ALWAYS open and read it.",
                keywords = listOf("Images", "Screenshot")),
        ))
        assertEquals(
            listOf("Remove Custom Performance Work", "Read Image Attachment"),
            WorldBook.migrateNames(invalid).entries.map { it.title },
        )
    }

    @Test fun collisionPrefersDescriptiveAlternativeOverSuffix() {
        // Same cleaned title, different content: the second entry gets
        // its own descriptive name, not "High Priority 2"-style suffix.
        val book = WorldBook.Book(entries = listOf(
            entry("a", "⛔ HIGH PRIORITY — When any task depends on external " +
                "reference data, LOOK IT UP FIRST before acting.",
                "⛔ HIGH PRIORITY — When any task depends on external " +
                    "reference data, LOOK IT UP FIRST before acting.",
                keywords = listOf("reference", "lookup")),
            entry("b", "⛔ HIGH PRIORITY - BEFORE ANY RESPONSE: Address EVERY element",
                "⛔ HIGH PRIORITY - BEFORE ANY RESPONSE: Address EVERY " +
                    "element in the user's message.",
                keywords = listOf("input", "message", "address")),
        ))
        val titles = WorldBook.migrateNames(book).entries.map { it.title }
        assertEquals(
            listOf("Look Up Reference Data First", "Address Every Message Element"),
            titles,
        )
        assertTrue(titles.none { it.matches(Regex(""".* \d+$""")) })
    }

    /**
     * Standing-rule labels and mid-word truncated label titles from a
     * real book (synthetic fixtures): generic "Standing User Rule" /
     * "User Rule" and truncated "New User Rule Output-Completion
     * Carr" / "Standing User Rule Ne" are poor generated names and
     * regenerate descriptively from the preserved original.
     */
    @Test fun standingRuleAndTruncatedNamesRegenerate() {
        fun migrated(id: String, poor: String, original: String,
                     keywords: List<String>, content: String) = entry(
            id, poor, content, keywords = keywords,
            extra = mapOf(WorldBook.ORIGINAL_TITLE_KEY to JsonPrimitive(original)),
        )
        val book = WorldBook.Book(entries = listOf(
            migrated(
                "outbound", "Standing User Rule",
                "STANDING USER RULE: NO OUTBOUND MESSAGES WITHOUT EXPLICIT PERMISSION",
                listOf("outbound", "messages", "permission"),
                "STANDING USER RULE: NO OUTBOUND MESSAGES WITHOUT " +
                    "EXPLICIT PERMISSION. Ask first, every time.",
            ),
            migrated(
                "carryover", "User Rule",
                "USER RULE — OUTPUT COMPLETION CARRYOVER",
                listOf("output", "completion", "carryover"),
                "OUTPUT COMPLETION CARRYOVER — when a response is cut " +
                    "off, resume from the cut point.",
            ),
            migrated(
                "truncated", "New User Rule Output-Completion Carr",
                "NEW USER RULE: OUTPUT-COMPLETION CARRYOVER",
                listOf("output", "completion", "carryover"),
                "Output-completion carryover: when a response is cut " +
                    "off, resume from the cut point.",
            ),
            migrated(
                "never-send", "Standing User Rule Ne",
                "STANDING USER RULE: NEVER SEND WITHOUT PERMISSION",
                listOf("send", "permission"),
                "STANDING USER RULE: NEVER SEND WITHOUT PERMISSION. " +
                    "Drafts stay drafts until approved.",
            ),
        ))
        val out = WorldBook.migrateNames(book)
        // The carryover fixtures' content opens with the full phrase,
        // so the generated name shrinks below the copy-the-opening
        // threshold ("Output Completion Carryover" as a title would
        // itself fail validation against that content).
        assertEquals(
            listOf(
                "No Outbound Messages Without Explicit Permission",
                "Output Completion",
                "Output-completion",
                "Never Send Without Permission",
            ),
            out.entries.map { it.title },
        )
        out.entries.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateEntry(it))
            assertTrue(!WorldBook.isPoorGeneratedName(it.title))
            assertEquals(
                it.title,
                (it.extra[WorldBook.GENERATED_TITLE_KEY] as JsonPrimitive).contentOrNull,
            )
        }
        assertEquals(out, WorldBook.migrateNames(out))
    }

    /**
     * Future entries, not just the current book: programmatic upsert
     * (agent/tool creation) with a doctrine, generic, fragment,
     * snake_case, truncated, or missing title generates a descriptive
     * name immediately, preserving the original and marking the
     * generated title.
     */
    @Test fun futureUpsertGeneratesDescriptiveNames() {
        val cases = listOf(
            Triple(
                "MISTAKE_LEARNING_AND_TOOL_PREVENTION (canonical all-in-one)",
                "MISTAKE_LEARNING_AND_TOOL_PREVENTION (canonical " +
                    "all-in-one: Part A protocol + Part B rules). " +
                    "PART A — ON ANY MISTAKE/ERROR: learn.",
                "Mistake Learning Tool Prevention",
            ),
            Triple(
                "USER ORDER 2026-11-12 04:36 CDT: remove all custom performance work",
                "USER ORDER 2026-11-12 04:36 CDT: remove all custom " +
                    "performance work from BOTH Banana Native and Eden " +
                    "Optimized Nightly.",
                "Remove Custom Performance Work",
            ),
            Triple(
                "High Priority",
                "⛔ HIGH PRIORITY — When any task depends on external " +
                    "reference data, LOOK IT UP FIRST before acting.",
                "Look Up Reference Data First",
            ),
            Triple(
                "Whenever the user's",
                "WHENEVER the user's message contains an image " +
                    "attachment: ALWAYS open and read it first.",
                "Read Image Attachment",
            ),
            Triple(
                "Standing User Rule",
                "Standing user rule: no outbound messages without " +
                    "explicit permission. Ask first, every time.",
                "No Outbound Messages Without Explicit Permission",
            ),
            Triple(
                "New User Rule Output-Completion Carr",
                "Output-completion carryover: when a response is cut " +
                    "off, resume from the cut point.",
                // Full phrase would copy the content opening; the
                // generated name shrinks below that threshold.
                "Output-completion",
            ),
            Triple("", "# Dragon Hoard\n\nGold.", "Dragon"),
        )
        for ((index, triple) in cases.withIndex()) {
            val (title, content, expected) = triple
            val book = WorldBook.upsertEntry(
                WorldBook.Book(),
                entry("future-$index", title, content,
                    keywords = listOf("reference", "lookup", "output",
                        "completion", "carryover", "permission")),
                now = "2026-12-23T00:00:00Z")
            val saved = book.entries.single()
            assertEquals("upsert title <$title>", expected, saved.title)
            assertEquals(emptyList<String>(), WorldBook.validateEntry(saved))
            assertTrue(!WorldBook.isPoorGeneratedName(saved.title))
            assertEquals(
                saved.title,
                (saved.extra[WorldBook.GENERATED_TITLE_KEY] as JsonPrimitive)
                    .contentOrNull,
            )
            if (title.isNotBlank()) {
                assertEquals(
                    title,
                    (saved.extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                        .contentOrNull,
                )
            }
        }
        // An identical duplicate upserted later suffixes
        // deterministically instead of taking an alternative name
        // from the same content.
        var book = WorldBook.upsertEntry(
            WorldBook.Book(), entry("one", screenshotTitle, screenshotContent),
            now = "2026-12-23T00:00:00Z")
        book = WorldBook.upsertEntry(
            book, entry("two", screenshotTitle, screenshotContent),
            now = "2026-12-23T00:00:00Z")
        assertEquals(
            listOf("Repo-First Coding", "Repo-First Coding 2"),
            book.entries.map { it.title }.sorted(),
        )
    }

    /**
     * Import paths rename poor titles on import, not at next load:
     * merge (upsert per entry/group) and mass-transfer replace
     * (migrateNames with regeneratePoorNames) both produce
     * descriptive names for generic, time-only, fragment, truncated,
     * and fallback titles, groups included.
     */
    @Test fun importPathsGenerateDescriptiveNames() {
        val imported = WorldBook.parse(
            """{"version":2,"groups":[{"id":"refs","name":"High Priority",
               "description":"Reference data lookup rules for every build.",
               "entries":[
               {"id":"lookup","title":"High Priority",
                "keywords":["reference","lookup"],
                "content":"⛔ HIGH PRIORITY — When any task depends on external reference data, LOOK IT UP FIRST before acting."},
               {"id":"banana","title":"04:36 Cdt",
                "keywords":["Banana Native","performance","remove"],
                "content":"USER ORDER 2026-11-12 04:36 CDT: remove all custom performance work from Banana Native."},
               {"id":"images","title":"Whenever the user's",
                "keywords":["Images","Screenshot"],
                "content":"WHENEVER the user's message contains an image attachment: ALWAYS open and read it."},
               {"id":"truncated","title":"New User Rule Output-Completion Carr",
                "keywords":["output","completion","carryover"],
                "content":"Output-completion carryover: when a response is cut off, resume from the cut point."},
               {"id":"mistake","title":"Worldbook Entry",
                "keywords":["mistake","learn"],
                "content":"MISTAKE_LEARNING_AND_TOOL_PREVENTION (canonical all-in-one: Part A protocol). PART A — ON ANY MISTAKE/ERROR: learn."}
               ]}]}""")
        val expected = mapOf(
            "lookup" to "Look Up Reference Data First",
            "banana" to "Remove Custom Performance Work",
            "images" to "Read Image Attachment",
            // Full phrase would copy the content opening (see above).
            "truncated" to "Output-completion",
            "mistake" to "Mistake Learning Tool Prevention",
        )
        val merged = WorldBook.merge(WorldBook.Book(), imported)
        assertEquals(expected, merged.entries.associate { it.id to it.title })
        assertEquals(
            "Reference Data Lookup Rules For Every Build",
            merged.groups.single().name,
        )
        merged.entries.forEach {
            assertEquals(emptyList<String>(), WorldBook.validateEntry(it))
            assertTrue(!WorldBook.isPoorGeneratedName(it.title))
            assertTrue(it.extra.containsKey(WorldBook.ORIGINAL_TITLE_KEY))
            assertTrue(it.extra.containsKey(WorldBook.GENERATED_TITLE_KEY))
        }
        val (replaced, _) = MassTransfer.applyWorldBook(
            WorldBook.Book(), WorldBook.serialize(imported),
            MassImportMode.REPLACE)
        assertEquals(expected, replaced.entries.associate { it.id to it.title })
        assertEquals(
            "Reference Data Lookup Rules For Every Build",
            replaced.groups.single().name,
        )
    }

    /**
     * Editor path: a deliberate human title is never silently
     * overridden on save; instead the editor offers the descriptive
     * suggestion. Re-saving an existing entry with its title
     * unchanged never retitles it on any path.
     */
    @Test fun editorKeepsDeliberateTitleAndOffersSuggestion() {
        val content = "⛔ HIGH PRIORITY — When any task depends on " +
            "external reference data, LOOK IT UP FIRST before acting."
        val keywords = listOf("reference", "lookup")
        assertEquals(
            "Look Up Reference Data First",
            WorldBook.suggestedName("High Priority", content, keywords = keywords),
        )
        assertEquals(null, WorldBook.suggestedName("Repo-First Coding", content))
        val saved = WorldBook.upsertEntry(
            WorldBook.Book(),
            entry("human", "High Priority", content, keywords = keywords),
            now = "2026-12-23T00:00:00Z", generatePoorName = false)
        assertEquals("High Priority", saved.entries.single().title)
        assertTrue(saved.entries.single().extra.isEmpty())
        // Editing that entry's content later, even programmatically,
        // does not retitle it while the title is unchanged.
        val edited = WorldBook.upsertEntry(
            saved,
            saved.entries.single().copy(content = "$content Never guess."),
            now = "2026-12-23T00:00:00Z")
        assertEquals("High Priority", edited.entries.single().title)
        // Groups: same split.
        assertEquals(
            "Reference Data Lookup Rules For Every Build",
            WorldBook.suggestedName(
                "High Priority",
                "Reference data lookup rules for every build.",
                fallback = "Worldbook Group", contentIsDescription = true),
        )
        val groupBook = WorldBook.upsertGroup(
            WorldBook.Book(),
            WorldBook.Group("refs", "High Priority",
                "Reference data lookup rules for every build."),
            generatePoorName = false)
        assertEquals("High Priority", groupBook.groups.single().name)
        val generatedGroup = WorldBook.upsertGroup(
            WorldBook.Book(),
            WorldBook.Group("refs", "High Priority",
                "Reference data lookup rules for every build."))
        assertEquals(
            "Reference Data Lookup Rules For Every Build",
            generatedGroup.groups.single().name,
        )
        assertEquals(
            "High Priority",
            (generatedGroup.groups.single()
                .extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive).contentOrNull,
        )
        assertTrue(generatedGroup.groups.single()
            .extra.containsKey(WorldBook.GENERATED_NAME_KEY))
    }

    @Test fun loadMigratesAndSavesBackOnce() {
        val workspace = Files.createTempDirectory("wb-migrate").toFile()
        val dir = File(workspace, ".harness/skills/worldbook")
        dir.mkdirs()
        val file = File(dir, "entries.json")
        file.writeText(
            """{"entries":[{"id":"doctrine","title":"$screenshotTitle",
               "keywords":["code"],"always":true,
               "content":"Use for every build, fork, patch."}]}""")
        val loaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals("Repo-First Coding Doctrine", loaded.book.entries.single().title)
        // Saved back: the file now holds the migrated book, with the
        // original title preserved and a timestamped backup alongside.
        val onDisk = WorldBook.parse(file.readText())
        assertEquals("Repo-First Coding Doctrine", onDisk.entries.single().title)
        assertEquals(
            screenshotTitle,
            (onDisk.entries.single().extra[WorldBook.ORIGINAL_TITLE_KEY] as JsonPrimitive)
                .contentOrNull,
        )
        val backups = dir.listFiles().orEmpty()
            .filter { it.name.startsWith("entries.backup-") }
        assertEquals(1, backups.size)
        assertTrue(backups.single().readText().contains(screenshotTitle))
        // Second load is a no-op: same book, no new backup, file stable.
        val before = file.readText()
        val reloaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals(loaded.book, reloaded.book)
        assertEquals(before, file.readText())
        assertEquals(1, dir.listFiles().orEmpty()
            .count { it.name.startsWith("entries.backup-") })
    }

    @Test fun loadLeavesValidStoreUntouched() {
        val workspace = Files.createTempDirectory("wb-valid").toFile()
        val dir = File(workspace, ".harness/skills/worldbook")
        dir.mkdirs()
        val file = File(dir, "entries.json")
        val text = """{"entries":[{"id":"dragon","title":"Dragon","content":"Guards."}]}"""
        file.writeText(text)
        val loaded = WorldBook.load(FileFs(workspace)) as WorldBook.LoadResult.Loaded
        assertEquals("Dragon", loaded.book.entries.single().title)
        assertEquals(text, file.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.contains("backup") })
    }

    @Test fun migrationPreservesOrderAndNeverOscillates() {
        // Cache: renaming must not reorder injection (a reorder busts
        // the prefix even with identical content), a second migration
        // must be a no-op, and re-importing either the renamed book
        // or the original poor book must land on the same names.
        fun always(id: String, title: String, groupId: String, content: String) =
            WorldBook.Entry(
                id = id, title = title, keywords = listOf("dragon"),
                always = true, content = content, groupId = groupId,
                groupPath = groupId,
                injectionTarget = WorldBook.InjectionTarget.SYSTEM,
            )
        val book = WorldBook.Book(
            groups = listOf(
                WorldBook.Group("g-zebra", "Zebra"),
                WorldBook.Group("g-alpha", "Alpha"),
            ),
            entries = listOf(
                always("e1", screenshotTitle, "g-zebra", screenshotContent),
                always("e2", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
                    "g-alpha", "Core rules body."),
                // Identical duplicate of e2: suffixes, never reorders.
                always("e3", "CORE RULES DOCTRINE - ALWAYS ACTIVE (2026-11-11, user order)",
                    "g-alpha", "Core rules body."),
                always("e4", "Dragon Hoard", "g-zebra", "Guards gold."),
            ),
        )
        val frozenIds = { b: WorldBook.Book ->
            val text = WorldBook.match(b, "dragon").frozenAppend
            listOf("e1", "e2", "e3", "e4")
                .sortedBy { text.indexOf("(id=$it)") }
        }
        val orderBefore = frozenIds(book)
        val migrated = WorldBook.migrateNames(book)
        assertEquals(book.groups.map { it.id }, migrated.groups.map { it.id })
        assertEquals(book.entries.map { it.id }, migrated.entries.map { it.id })
        assertEquals(orderBefore, frozenIds(migrated))
        // One batched migration, then stable forever.
        assertEquals(migrated, WorldBook.migrateNames(migrated))
        val titles = migrated.entries.associate { it.id to it.title }
        assertEquals(titles,
            WorldBook.merge(migrated, migrated).entries.associate { it.id to it.title })
        assertEquals(titles,
            WorldBook.merge(migrated, book).entries.associate { it.id to it.title })
        assertEquals(titles,
            WorldBook.migrateNames(WorldBook.parse(WorldBook.serialize(migrated)))
                .entries.associate { it.id to it.title })
    }

    @Test fun autoCreatedGroupGetsRealNameNotSlug() {
        // Entry upserted into an unknown group auto-creates it: the name
        // is derived from the slug id, never the slug itself.
        val book = WorldBook.upsertEntry(
            WorldBook.Book(),
            entry("e1", "Dragon", groupId = "study-guard-rules"),
            now = "2026-12-23T00:00:00Z")
        val group = book.groups.single()
        assertEquals("study-guard-rules", group.id)
        assertEquals("Study Guard Rules", group.name)
        assertEquals("Study Guard Rules", book.entries.single().groupPath)
        assertEquals(
            "study-guard-rules",
            (group.extra[WorldBook.ORIGINAL_NAME_KEY] as JsonPrimitive).contentOrNull)
        assertEquals(
            "Study Guard Rules",
            (group.extra[WorldBook.GENERATED_NAME_KEY] as JsonPrimitive).contentOrNull)
        // Idempotent through migration and serialize/parse.
        assertEquals(book, WorldBook.migrateNames(book))
        assertEquals(
            "Study Guard Rules",
            WorldBook.migrateNames(WorldBook.parse(WorldBook.serialize(book)))
                .groups.single().name)
        // A future entry into the same group neither recreates nor
        // renames it; acronyms in slugs stay acronyms.
        val more = WorldBook.upsertEntry(
            book, entry("e2", "Hoard", groupId = "study-guard-rules"),
            now = "2026-12-23T00:00:00Z")
        assertEquals(book.groups, more.groups)
        val acronym = WorldBook.upsertEntry(
            WorldBook.Book(),
            entry("e3", "Cache", groupId = "ah2-mcp-cache"),
            now = "2026-12-23T00:00:00Z")
        assertEquals("AH2 MCP Cache", acronym.groups.single().name)
        // Blank group id lands in Ungrouped, not a nameless auto group.
        val blank = WorldBook.upsertEntry(
            WorldBook.Book(), entry("e4", "Dragon", groupId = " "),
            now = "2026-12-23T00:00:00Z")
        assertEquals(WorldBook.UNGROUPED_ID, blank.entries.single().groupId)
        assertEquals("Ungrouped", blank.groups.single().name)
    }

    @Test fun existingSlugGroupsMigrateIdempotentlyHumanRenamesKept() {
        val book = WorldBook.Book(
            groups = listOf(
                WorldBook.Group("study-guard-rules", "study-guard-rules"),
                WorldBook.Group("study_guard_rules", "study_guard_rules"),
                // Human rename: real name, never touched.
                WorldBook.Group("cache-doctrine", "My Cache Rules"),
                // Nothing descriptive in the slug: description names it.
                WorldBook.Group("group-2", "group-2",
                    "Reference data lookup rules for every build."),
                WorldBook.Group("group-3", "group-3"),
            ),
            entries = listOf(
                entry("e1", "Dragon", groupId = "study-guard-rules"),
                entry("e2", "Hoard", groupId = "cache-doctrine"),
            ),
        )
        val migrated = WorldBook.migrateNames(book)
        val names = migrated.groups.associate { it.id to it.name }
        assertEquals("Study Guard Rules", names["study-guard-rules"])
        // Slug variants collide deterministically, never duplicate.
        assertEquals("Study Guard Rules 2", names["study_guard_rules"])
        assertEquals("My Cache Rules", names["cache-doctrine"])
        assertEquals(
            "Reference Data Lookup Rules For Every Build", names["group-2"])
        assertEquals("Worldbook Group", names["group-3"])
        assertEquals(
            "Study Guard Rules",
            migrated.entries.first { it.id == "e1" }.groupPath)
        assertEquals(migrated, WorldBook.migrateNames(migrated))
        assertEquals(
            migrated.groups.associate { it.id to it.name },
            WorldBook.migrateNames(WorldBook.parse(WorldBook.serialize(migrated)))
                .groups.associate { it.id to it.name })
        // Import paths: merge and replace both rename slug groups.
        val imported = WorldBook.parse(
            """{"groups":[{"id":"phone-rules","entries":[
              {"id":"x","title":"Dragon","content":"Guards gold."}]}]}""")
        assertEquals("phone-rules", imported.groups.single().name)
        assertEquals(
            "Phone Rules",
            WorldBook.merge(WorldBook.Book(), imported).groups.single().name)
        assertEquals(
            "Phone Rules",
            WorldBook.migrateNames(imported, regeneratePoorNames = true)
                .groups.single().name)
        // Editor path: slug renames even with generatePoorName = false,
        // while a deliberate poor-but-real name is kept (covered above).
        val editor = WorldBook.upsertGroup(
            WorldBook.Book(),
            WorldBook.Group("phone-rules", "phone-rules"),
            generatePoorName = false)
        assertEquals("Phone Rules", editor.groups.single().name)
        // Validation rejects a slug group name and suggests the real one.
        val errors = WorldBook.validateGroup(
            WorldBook.Group("phone-rules", "phone-rules"))
        assertTrue(errors.any { it.contains("not a slug") })
        assertEquals(
            "Phone Rules",
            WorldBook.suggestedName(
                "phone-rules", null,
                fallback = "Worldbook Group", contentIsDescription = true))
        assertEquals(
            emptyList<String>(),
            WorldBook.validateGroup(WorldBook.Group("phone-rules", "Phone Rules")))
    }
}
