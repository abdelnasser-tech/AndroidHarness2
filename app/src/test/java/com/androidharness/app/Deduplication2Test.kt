package com.androidharness.app

import com.androidharness.app.core.formatByteSize
import com.androidharness.app.core.splitMarkdownTableRow
import com.androidharness.app.data.env.isNewerVersion
import com.androidharness.app.tools.SearchSourceBudget
import com.androidharness.app.tools.readLimitText
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pre-existing duplicate helpers unified (dedupe slice 2): each canonical
 * body is byte-identical to the copies it replaced, so these pins hold the
 * shared behavior and the single-definition shape.
 */
class Deduplication2Test {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun versionCompareIgnoresSuffixAndPadsMissingParts() {
        assertTrue(isNewerVersion("1.7.0", "1.6.9"))
        assertTrue(isNewerVersion("1.7", "1.6.9"))
        assertTrue(isNewerVersion("2.0.0-rc1", "1.9.9"))
        assertFalse(isNewerVersion("1.7.0", "1.7.0"))
        assertFalse(isNewerVersion("1.6.9", "1.7"))
        assertFalse(isNewerVersion("1.7.0-beta", "1.7.0"))
    }

    @Test
    fun byteSizeFormatsBinaryUnits() {
        assertEquals("0 B", formatByteSize(-5))
        assertEquals("512 B", formatByteSize(512))
        assertEquals("1.5 KB", formatByteSize(1536))
        assertEquals("1.0 MB", formatByteSize(1024L * 1024))
    }

    @Test
    fun tableRowSplitHonorsEscapesAndEdgePipes() {
        assertEquals(listOf("a|b", "c"), splitMarkdownTableRow("| a\\|b | c |"))
        assertEquals(listOf("one", "", "three"), splitMarkdownTableRow("one | | three"))
        assertEquals(listOf("one", "two|"), splitMarkdownTableRow("one | two\\|"))
    }

    @Test
    fun readLimitTextEmptyWithoutBudgetAndExactWithOne() {
        val none: SearchSourceBudget? = null
        assertEquals("", none.readLimitText())
        val budget = SearchSourceBudget(maxSources = 100, maxReads = 3)
        assertEquals(
            "[Page read limit reached: 0/3 pages this turn. Answer from the pages already read.]",
            budget.readLimitText(),
        )
    }

    @Test
    fun unifiedHelpersHaveSingleDefinitionSites() {
        val env = listOf(
            "data/env/HarnessUserService.kt",
            "data/env/ShellTierRouter.kt",
        ).map(::source)
        for (text in env) {
            assertFalse(text.contains("fun gobble("))
            assertFalse(text.contains("fun signalGroup("))
            assertFalse(text.contains("fun killGroup("))
            assertTrue(text.contains("gobbleStream("))
            assertTrue(text.contains("killProcessGroup("))
        }
        val processGroups = source("data/env/ProcessGroups.kt")
        assertTrue(processGroups.contains("internal fun gobbleStream("))
        assertTrue(processGroups.contains("internal fun signalProcessGroup("))
        assertTrue(processGroups.contains("internal fun killProcessGroup("))

        for (name in listOf("data/env/CodeGraphManager.kt", "data/env/JadxManager.kt")) {
            assertTrue(source(name).contains("isNewerVersion(candidate, installed)"))
        }
        assertTrue(source("data/env/VersionCompare.kt").contains("internal fun isNewerVersion("))

        for (name in listOf("tools/BrowserTools.kt", "tools/MoreTools.kt")) {
            val text = source(name)
            assertFalse(text.contains("private fun readLimitText"))
            assertTrue(text.contains("readBudget.readLimitText()"))
        }

        for (name in listOf("ui/settings/BackupRestoreSheet.kt", "ui/setup/SetupScreen.kt")) {
            val text = source(name)
            assertFalse(text.contains("private fun animationsOff"))
            assertTrue(text.contains("import com.androidharness.app.ui.common.animationsOff"))
        }
        assertTrue(source("ui/common/Animations.kt").contains("internal fun animationsOff()"))

        assertFalse(source("data/audio/SpeechText.kt").contains("fun splitRow("))
        assertFalse(source("ui/chat/MarkdownTableLayout.kt").contains("fun splitTableRow("))
        assertTrue(source("core/MarkdownTableRow.kt").contains("internal fun splitMarkdownTableRow("))

        assertFalse(source("agent/PackageInstallPresentation.kt").contains("fun packageBytes("))
        assertFalse(source("ui/common/PackageInstallProgress.kt").contains("fun downloadSize("))
        assertTrue(source("core/ByteSize.kt").contains("internal fun formatByteSize("))

        for (name in listOf(
            "data/audio/DeepgramVoiceClient.kt",
            "data/audio/ElevenLabsClient.kt",
            "data/audio/ProviderVoiceClients.kt",
            "data/audio/OpenAiAudioClient.kt",
        )) {
            val text = source(name)
            assertFalse(text.contains("suspend fun execute("))
            assertTrue(text.contains("executeCancellable("))
        }
        assertTrue(source("data/audio/VoiceHttp.kt").contains("fun OkHttpClient.executeCancellable("))
        assertTrue(source("data/audio/VoiceHttp.kt").contains("fun Call.executeCancellable("))

        val behavior = source("ui/settings/AgentBehaviorSection.kt")
        assertFalse(behavior.contains("fun PermissionMode.description"))
        assertTrue(behavior.contains("import com.androidharness.app.ui.chat.components.description"))
        assertTrue(
            source("ui/chat/components/PermissionModeButton.kt")
                .contains("internal fun PermissionMode.description()"),
        )
    }
}
