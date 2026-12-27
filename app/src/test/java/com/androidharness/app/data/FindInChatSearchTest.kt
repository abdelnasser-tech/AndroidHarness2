package com.androidharness.app.data

import com.androidharness.app.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FindInChatSearchTest {
    private fun row(id: String, role: String, text: String, at: Long, toolCallId: String? = null, thinking: String = "", toolCallsJson: String = "[]") =
        MessageEntity(id, "s1", role, text, toolCallsJson, toolCallId, null, false, thinking = thinking, createdAt = at)

    private val rows = listOf(
        row("old-user", "USER", "Gallery old mention", 100),
        row("tool", "TOOL", "pm list packages Gallery com.example.gallery", 400, toolCallId = "c1"),
        row("thought", "ASSISTANT", "visible answer", 300, thinking = "Gallery thought"),
        row("activity", "ASSISTANT", "Gallery activity", 350, toolCallId = "c2"),
        row("new-assistant", "ASSISTANT", "Gallery newest answer", 500),
        row("embedded", "ASSISTANT", "<thinking>Gallery hidden</thinking>visible", 450),
        row("intermediate", "ASSISTANT", "Gallery memory checking", 600,
            toolCallsJson = """[{"id":"c3","name":"memory_search","argumentsJson":"{}"}]"""),
        row("search-card", "TOOL", "Search result\nGallery memory dump", 610, toolCallId = "c3"),
        row("harness", "SYSTEM", "[Harness context v1 section=memory]\nGallery dump", 620),
        row("user2", "USER", "Gallery again", 700),
        row("final2", "ASSISTANT", "Gallery final", 800),
    )

    @Test fun defaultExcludesToolThoughtActivityInAgentSessions() {
        val hits = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(listOf("final2", "user2", "new-assistant", "old-user"), hits.map { it.id })
    }

    @Test fun includeToolsAndThoughtsOptsBackIn() {
        val hits = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ALL, 200)
        assertTrue(hits.map { it.id }.containsAll(listOf("tool", "thought", "activity", "embedded", "intermediate", "search-card", "harness")))
    }

    @Test fun roleFilterAndNewestFirst() {
        assertEquals(listOf("user2", "old-user"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.USER, 200).map { it.id })
        assertEquals(listOf("final2", "new-assistant"), FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ASSISTANT, 200).map { it.id })
        val ordered = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        assertEquals(800L, ordered.first().createdAt)
    }

    // v126 device evidence: final bodies quoting Search result/memory
    // dumps and attachment paths surfaced in default search and sidebar.
    private val dumpQuotingFinal = row(
        "dump-final", "ASSISTANT",
        """
        Saved VERIFIED:
        - Memory ID: `38a112ed-afd7-4106-9c86-0879f06961d8` - Folder: Device & System - Keywords: samsung gallery, gpu lag - Text: "User reported Samsung Gallery is fine"

        Search result
        ... ID: `38a112ed-afd7-4106-9c86-0879f06961d8` - Folder: Device & System - Keywords: samsung gallery

        | clip | 16.69 | .harness/attachments/1225-203730-Screen_Recording_Gallery.mp4 |
        """.trimIndent(), 900)
    private val proseAndDumpFinal = row(
        "prose-final", "ASSISTANT",
        "Gallery lag was the GPU cap, not the app.\n" +
            "- Memory ID: `38a112ed-afd7-4106-9c86-0879f06961d8` - Folder: Device & System - Keywords: gallery\n" +
            "Closing prose about the fix.", 950)

    @Test fun embeddedDumpExcludedByDefaultIncludedWithTools() {
        val all = listOf(dumpQuotingFinal, proseAndDumpFinal)
        // Query only inside the quoted dump: no default hit, Tools hits.
        assertTrue(FindInChatSearch.filter(all, "Gallery", false, FindRoleFilter.ALL, 200)
            .map { it.id } == listOf("prose-final"))
        assertTrue(FindInChatSearch.filter(all, "Gallery", true, FindRoleFilter.ALL, 200)
            .map { it.id }.containsAll(listOf("dump-final", "prose-final")))
        assertTrue(FindInChatSearch.filter(all, "Folder", false, FindRoleFilter.ALL, 200).isEmpty())
        assertTrue(FindInChatSearch.filter(all, "Folder", true, FindRoleFilter.ALL, 200).isNotEmpty())
        assertTrue(FindInChatSearch.filter(all, "attachments", false, FindRoleFilter.ALL, 200).isEmpty())
        // Stripped prose (sidebar snippet source) keeps prose, drops dump.
        val prose = FindInChatSearch.proseText(proseAndDumpFinal)
        assertTrue(prose.contains("Gallery lag was the GPU cap"))
        assertTrue(prose.contains("Closing prose"))
        assertFalse(prose.contains("Folder"))
        assertFalse(prose.contains("38a112ed"))
        val dumpProse = FindInChatSearch.proseText(dumpQuotingFinal)
        assertFalse(dumpProse.contains("Gallery", ignoreCase = true))
        assertFalse(dumpProse.contains("attachments"))
        assertFalse(dumpProse.contains("Search result"))
    }

    // v127 device evidence: exact formats that survived whole-line stripping.
    private val inlineDumpFinal = row(
        "inline-dump", "ASSISTANT",
        "None were touched by this save. Saved VERIFIED: - Folder: Device & System - " +
            "Keywords: samsung gallery, gpu lag, thermal_pwrlevel, 160 mhz - " +
            "Text: \"2026-12-27: User reported Samsung Gallery is fine\"", 960)
    private val bulletDumpFinal = row(
        "bullet-dump", "ASSISTANT",
        "Matched incident applied first. None were touched by this save.\n\n" +
            "Saved VERIFIED:\n" +
            "- Memory ID: `38a112ed-afd7-4106-9c86-0879f06961d8`\n" +
            "- Folder: Device & System\n" +
            "- Keywords: samsung gallery, gpu lag\n" +
            "- Text: \"User reported Samsung Gallery is fine\"\n\n" +
            "Closing prose stays searchable.", 970)
    private val inventoryFinal = row(
        "inventory", "ASSISTANT",
        "Workspace scan done; `.harness/screenshots` **157.02 MiB**; " +
            "`.harness/gallery_frames` 10.07 MiB; Gallery prose conclusion here.", 980)

    @Test fun exactInlineAndBulletDumpsExcludedByDefault() {
        val all = listOf(inlineDumpFinal, bulletDumpFinal, inventoryFinal, proseAndDumpFinal)
        // Gallery only inside Folder/Keywords/Text dump: no default hit.
        val gallery = FindInChatSearch.filter(all, "Gallery", false, FindRoleFilter.ALL, 200).map { it.id }
        assertFalse(gallery.contains("inline-dump"))
        assertFalse(gallery.contains("bullet-dump"))
        // Prose Gallery still matches.
        assertTrue(gallery.containsAll(listOf("inventory", "prose-final")))
        for (q in listOf("Folder", "Keywords", "gallery_frames", "screenshots", "Saved VERIFIED")) {
            assertTrue("$q default empty",
                FindInChatSearch.filter(all, q, false, FindRoleFilter.ALL, 200).isEmpty())
            assertTrue("$q tools finds",
                FindInChatSearch.filter(all, q, true, FindRoleFilter.ALL, 200).isNotEmpty())
        }
        assertTrue(FindInChatSearch.filter(all, "Gallery", true, FindRoleFilter.ALL, 200)
            .map { it.id }.containsAll(listOf("inline-dump", "bullet-dump")))
        // Match words: underscore is a word character, so "gallery" never
        // matches "gallery_frames", even in raw Tools scope; the full
        // underscored word does.
        val framesOnly = listOf(row("frames", "ASSISTANT",
            "scan: `.harness/gallery_frames` 10.07 MiB", 990))
        assertTrue(FindInChatSearch.filter(framesOnly, "gallery", false, FindRoleFilter.ALL, 200).isEmpty())
        assertTrue(FindInChatSearch.filter(framesOnly, "gallery", true, FindRoleFilter.ALL, 200).isEmpty())
        assertTrue(FindInChatSearch.filter(framesOnly, "gallery_frames", true, FindRoleFilter.ALL, 200).isNotEmpty())
        // Snippet source: prose retained, dump gone.
        val inlineProse = FindInChatSearch.proseText(inlineDumpFinal)
        assertTrue(inlineProse.contains("None were touched by this save"))
        assertFalse(inlineProse.contains("Gallery", ignoreCase = true))
        assertFalse(inlineProse.contains("Folder"))
        val bulletProse = FindInChatSearch.proseText(bulletDumpFinal)
        assertTrue(bulletProse.contains("Closing prose stays searchable"))
        assertFalse(bulletProse.contains("Gallery", ignoreCase = true))
        // Legitimate prose mentioning folder:/keywords: is not a dump.
        val legit = row("legit", "ASSISTANT",
            "Check folder: /sdcard/Download for the export.\n" +
                "- keywords: battery lag, gallery drain\n" +
                "- folder: /sdcard/Download\n" +
                "Gallery conclusion stands.", 985)
        val legitProse = FindInChatSearch.proseText(legit)
        assertTrue(legitProse.contains("folder: /sdcard/Download"))
        assertTrue(legitProse.contains("keywords: battery lag"))
        assertTrue(legitProse.contains("Gallery conclusion stands"))
        assertTrue(FindInChatSearch.filter(listOf(legit), "Gallery", false, FindRoleFilter.ALL, 200).isNotEmpty())
        // Comma/dash inventory clauses drop, surrounding prose survives.
        val commaInv = row("comma-inv", "ASSISTANT",
            "Scan done, `.harness/gallery_frames` 10.07 MiB - Gallery prose after dash, closing note.", 986)
        val commaProse = FindInChatSearch.proseText(commaInv)
        assertTrue(commaProse.contains("Scan done"))
        assertTrue(commaProse.contains("Gallery prose after dash"))
        assertFalse(commaProse.contains("gallery_frames"))
        val invProse = FindInChatSearch.proseText(inventoryFinal)
        assertTrue(invProse.contains("Workspace scan done"))
        assertTrue(invProse.contains("Gallery prose conclusion"))
        assertFalse(invProse.contains("gallery_frames"))
        assertFalse(invProse.contains(".harness"))
    }

    @Test fun galleryCountsReconcileAndToolsOnlyAdds() {
        val all = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ALL, 200)
        val you = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.USER, 200)
        val assistant = FindInChatSearch.filter(rows, "Gallery", false, FindRoleFilter.ASSISTANT, 200)
        assertEquals(all.size, you.size + assistant.size)
        assertTrue(you.all { it.role == "USER" })
        assertTrue(assistant.all { FindInChatSearch.isVisibleMessage(it) })
        val withTools = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ALL, 200)
        assertTrue(withTools.size > all.size)
        // You stays user-only even when Tools is on; Assistant+Tools adds
        // assistant thoughts/activity and tool rows, never user rows.
        assertEquals(you.map { it.id },
            FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.USER, 200).map { it.id })
        val assistantTools = FindInChatSearch.filter(rows, "Gallery", true, FindRoleFilter.ASSISTANT, 200)
        assertTrue(assistantTools.map { it.id }.containsAll(assistant.map { it.id }))
        assertTrue(assistantTools.size > assistant.size)
        assertTrue(assistantTools.none { it.role == "USER" })
    }

    @Test fun matchWordsRejectsPrefixAndUnderscoreContainsMatchesBoth() {
        val gallery = listOf(row("g", "ASSISTANT", "Samsung Gallery is fine", 1000))
        val frames = listOf(row("f", "ASSISTANT", "scan gallery_frames done", 1001))
        // Match words: gall is not Gallery, gallery is not gallery_frames.
        assertTrue(FindInChatSearch.filter(gallery, "gall", false, FindRoleFilter.ALL, 200).isEmpty())
        assertTrue(FindInChatSearch.filter(gallery, "gallery", false, FindRoleFilter.ALL, 200).isNotEmpty())
        assertTrue(FindInChatSearch.filter(frames, "gallery", false, FindRoleFilter.ALL, 200).isEmpty())
        assertTrue(FindInChatSearch.filter(frames, "gallery_frames", false, FindRoleFilter.ALL, 200).isNotEmpty())
        // Contains text: substring matches both.
        assertTrue(FindInChatSearch.filter(gallery, "gall", false, FindRoleFilter.ALL, 200, exactPhrase = true).isNotEmpty())
        assertTrue(FindInChatSearch.filter(frames, "gallery", false, FindRoleFilter.ALL, 200, exactPhrase = true).isNotEmpty())
    }
}
