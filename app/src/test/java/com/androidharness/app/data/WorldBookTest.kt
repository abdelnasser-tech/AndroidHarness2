package com.androidharness.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldBookTest {
    private val v2 = """
        {
          "version": 2,
          "character_cards": { "alice": { "name": "Alice" }, "bob": { "name": "Bob" } },
          "groups": [
            {
              "id": "core", "name": "Core Rules", "parent_id": null,
              "entries": [
                {
                  "id": "always-rule", "title": "Always rule", "keywords": [],
                  "always": true, "content": "Always visible.",
                  "character_card_ids": [], "related": []
                },
                {
                  "id": "dragon", "title": "Dragon", "keywords": ["Dragon", "north gate"],
                  "always": false, "content": "The dragon guards the north gate.",
                  "character_card_ids": [], "related": ["castle"]
                }
              ]
            },
            {
              "id": "places", "name": "Places", "parent_id": "core",
              "entries": [
                {
                  "id": "castle", "title": "Castle", "keywords": ["castle"],
                  "always": false, "content": "The castle has a moat.",
                  "character_card_ids": [], "related": ["treasure"]
                },
                {
                  "id": "treasure", "title": "Treasure", "keywords": ["gold"],
                  "always": false, "content": "Gold is under the tower.",
                  "character_card_ids": [], "related": []
                },
                {
                  "id": "alice-secret", "title": "Alice lore", "keywords": ["dragon"],
                  "always": false, "content": "Only Alice knows this.",
                  "character_card_ids": ["alice"], "related": ["bob-secret"]
                },
                {
                  "id": "bob-secret", "title": "Bob lore", "keywords": ["bob"],
                  "always": false, "content": "Only Bob knows this.",
                  "character_card_ids": ["bob"], "related": []
                }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test fun v2KeywordAlwaysRelatedAndGroupPath() {
        val book = WorldBook.parse(v2)
        val match = WorldBook.match(book, "Tell me about the DRAGON")

        assertEquals(
            listOf("always-rule", "dragon", "castle", "treasure"),
            match.entries.map { it.id },
        )
        assertTrue(match.rendered.contains("Core Rules / Places"))
        assertTrue(match.rendered.contains("The dragon guards"))
        assertFalse(match.rendered.contains("Only Alice"))
        assertFalse(match.rendered.contains("Only Bob"))
        assertTrue(match.rendered.length <= WorldBook.MAX_INJECTION_CHARS)
    }

    @Test fun characterBindingByIdAndNameDoesNotLeakThroughRelated() {
        val book = WorldBook.parse(v2)

        val byName = WorldBook.match(book, "dragon", characterIds = listOf("Alice"))
        assertTrue(byName.entries.any { it.id == "alice-secret" })
        assertFalse(byName.entries.any { it.id == "bob-secret" })

        val byId = WorldBook.match(book, "dragon", characterIds = listOf("alice"))
        assertEquals(byName.entries.map { it.id }, byId.entries.map { it.id })

        val none = WorldBook.match(book, "dragon")
        assertFalse(none.entries.any { it.id.endsWith("-secret") })
    }

    @Test fun groupFilterIncludesDescendantsForSeeds() {
        val book = WorldBook.parse(v2)
        val places = WorldBook.match(book, "castle", group = "Places")
        assertEquals(listOf("castle", "dragon", "treasure"), places.entries.map { it.id }.sorted())
        // Always-on seed is outside Places, so it is filtered out; related
        // expansion may still cross into Core Rules.
        assertFalse(places.entries.any { it.id == "always-rule" })

        val core = WorldBook.match(book, "unrelated", group = "core")
        assertEquals(listOf("always-rule"), core.entries.map { it.id })

        val missing = WorldBook.match(book, "dragon", group = "nope")
        assertTrue(missing.entries.isEmpty())
        assertEquals("", missing.rendered)
    }

    @Test fun legacyFlatFormatStillReadable() {
        val book = WorldBook.parse(
            """
            {"entries":[
              {"id":"bqs","title":"BQS","keywords":"bqs, version","content":"Legacy content."},
              {"id":"plain","title":"Plain","keywords":["plain"],"text":"Text alias."}
            ]}
            """.trimIndent(),
        )

        assertEquals(2, book.entries.size)
        assertEquals("Imported", book.entries.first().groupPath)
        val match = WorldBook.match(book, "what BQS version")
        assertEquals(listOf("bqs"), match.entries.map { it.id })
        assertTrue(match.rendered.contains("Legacy content."))
    }

    @Test fun deterministicOrderAndDuplicateIds() {
        val book = WorldBook.parse(
            """
            {"version":2,"groups":[
              {"id":"z","name":"Zulu","entries":[
                {"id":"same","title":"Zed","keywords":["hit"],"content":"z"},
                {"id":"a","title":"A","keywords":["hit"],"content":"a"}
              ]},
              {"id":"a-group","name":"Alpha","entries":[
                {"id":"same","title":"Alpha same","keywords":["hit"],"content":"alpha"},
                {"id":"b","title":"B","keywords":["hit"],"content":"b"}
              ]}
            ]}
            """.trimIndent(),
        )

        val first = WorldBook.match(book, "hit")
        val second = WorldBook.match(book, "hit")
        assertEquals(first, second)
        assertEquals(listOf("b", "same", "a"), first.entries.map { it.id })
        assertEquals("Alpha same", first.entries.first { it.id == "same" }.title)
    }

    @Test fun injectionCapIsHardAndMarked() {
        val huge = "x".repeat(20_000)
        val book = WorldBook.parse(
            """{"entries":[{"id":"huge","title":"Huge","keywords":["huge"],"content":"$huge"}]}""",
        )
        val match = WorldBook.match(book, "huge")

        assertTrue(match.truncated)
        assertTrue(match.rendered.length <= WorldBook.MAX_INJECTION_CHARS)
        assertTrue(match.rendered.contains("Worldbook truncated"))

        val tiny = WorldBook.match(book, "huge", maxChars = 40)
        assertTrue(tiny.rendered.length <= 40)
    }

    @Test fun blankQueryOnlyAlwaysAndNoMatchRendersEmpty() {
        val book = WorldBook.parse(v2)
        assertEquals(
            listOf("always-rule"),
            WorldBook.match(book, "").entries.map { it.id },
        )

        val noAlways = WorldBook.parse(
            """{"entries":[{"id":"x","title":"X","keywords":["x"],"content":"x"}]}""",
        )
        val none = WorldBook.match(noAlways, "nothing")
        assertTrue(none.entries.isEmpty())
        assertEquals("", none.rendered)
        assertFalse(none.truncated)
    }

    @Test fun malformedEntriesSkippedAndBadRootRejected() {
        val book = WorldBook.parse(
            """{"entries":[{"id":"bad"},{"id":"ok","title":"OK","keywords":["ok"],"content":"fine"}]}""",
        )
        assertEquals(listOf("ok"), book.entries.map { it.id })

        var rejected = false
        try {
            WorldBook.parse("[]")
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }
}
