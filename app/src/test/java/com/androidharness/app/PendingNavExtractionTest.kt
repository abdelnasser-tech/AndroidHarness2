package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the pending nav/share extraction: the seven channels
 * live in PendingNavChannels verbatim (same flow types, buffer, and
 * initial values), the container only getter-delegates so call sites
 * keep the identical flow instances, and the trim/low-memory dedupe
 * keeps each callback's distinct guard and signal placement.
 */
class PendingNavExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerGetterDelegatesEveryChannel() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("val pendingNav = PendingNavChannels()"))
        for (name in listOf(
            "pendingSessionId", "pendingSubagentChat", "pendingImportedWorkspace",
            "pendingShare", "pendingCodeDraft", "pendingAgentPrompt",
            "pendingSettingsScroll",
        )) {
            assertTrue(name, app.contains("val $name get() = pendingNav.$name"))
        }
        // Channel construction moved out of the container entirely
        // (configurationRevision's own MutableStateFlow stays).
        assertFalse(app.contains("MutableSharedFlow"))
        assertFalse(app.contains("MutableStateFlow<Pair<String, String>?>"))
        assertFalse(app.contains("PendingShare?>"))
        assertFalse(app.contains("CodeChatDraft?>"))
    }

    @Test
    fun movedChannelsAreVerbatim() {
        val moved = source("PendingNavChannels.kt")
        for (literal in listOf(
            "class PendingNavChannels",
            "val pendingSessionId = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)",
            "val pendingSubagentChat = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)",
            "val pendingImportedWorkspace = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)",
            "val pendingShare = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.data.PendingShare?>(null)",
            "val pendingCodeDraft = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.ui.files.CodeChatDraft?>(null)",
            "val pendingAgentPrompt = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)",
            "val pendingSettingsScroll = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
    }

    @Test
    fun memoryCallbacksKeepDistinctGuards() {
        val app = source("HarnessApp.kt")
        // Trim: signal + drops only when initialized and level is high.
        assertTrue(app.contains(
            "if (::container.isInitialized && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {",
        ))
        // Low-memory: signal unconditional, drops guarded by init only.
        val low = app.substringAfter("override fun onLowMemory()")
        assertTrue(low.indexOf("ImageHeapPressure.signal()") < low.indexOf("if (::container.isInitialized)"))
        // One shared cache-drop block, called from both callbacks.
        assertEquals(1, Regex("clearMessageCache\\(\\)").findAll(app).count())
        assertEquals(1, Regex("releaseCachedModel\\(\\)").findAll(app).count())
        assertEquals(3, Regex("releaseMemoryCaches\\(\\)").findAll(app).count())
    }
}
