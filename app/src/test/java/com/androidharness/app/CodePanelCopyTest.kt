package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin: every terminal-style panel (the red Failed tool box in
 * particular) carries a header copy button copying the full, untruncated
 * payload. Display truncates at 4000 chars; copy must not. The button lives
 * in the header, outside the scrollable text, so it cannot fight scroll,
 * selection, long-press, or the parent card's expand toggle.
 */
class CodePanelCopyTest {
    private fun source(path: String): String =
        File("src/main/java/com/androidharness/app/$path").readText()

    @Test
    fun codePanelHeaderHasCopyButtonWithFeedback() {
        val kit = source("ui/chat/components/CodingCardKit.kt")
        val panel = kit.substringAfter("internal fun CodePanel(")
        assertTrue(panel.contains("Icons.Filled.ContentCopy"))
        assertTrue(panel.contains("copyToClipboard(context"))
        // Feedback: icon swaps to a check and the description reads Copied.
        assertTrue(panel.contains("Icons.Filled.Check"))
        assertTrue(panel.contains("R.string.rich_copied"))
        // Accessible label, localized.
        assertTrue(panel.contains("R.string.ui_copy"))
        // Payload defaults to the text without the shell prompt.
        assertTrue(panel.contains("val payload = copyText ?: text"))
        // Blank payloads get no dead button.
        assertTrue(panel.contains("if (payload.isNotBlank())"))
        // Button precedes the scrollable text in the header row.
        assertTrue(panel.indexOf("ContentCopy") < panel.indexOf("verticalScroll"))
    }

    @Test
    fun truncatedResultPanelsCopyFullText() {
        val tool = source("ui/chat/components/ToolCallCard.kt")
        assertTrue(tool.contains("copyText = it.text"))
        assertTrue(tool.contains("R.string.copy_tool_output"))
        // A failed grep/search/web result gets the red panel + copy, not the
        // clickable-paths surface that has neither.
        assertTrue(tool.contains("if (!it.isError && call.name in listOf(\"grep\""))
        val browser = source("ui/chat/components/BrowserToolCard.kt")
        assertTrue(browser.contains("copyText = text"))
        val subagent = source("ui/chat/components/SubagentCard.kt")
        assertTrue(subagent.contains("copyText = it.text"))
        assertTrue(subagent.contains("tone = WorkState.Failed"))
        val pkg = source("ui/chat/components/PackageInstallCard.kt")
        assertTrue(pkg.contains("copyText = it.text"))
        val pr = source("ui/github/PullRequestUi.kt")
        assertTrue(pr.contains("copyText = it.text"))
        val screen = source("ui/subagent/SubagentScreen.kt")
        assertTrue(screen.contains("copyText = result!!.text"))
    }

    @Test
    fun noResultPanelCopiesTheTruncatedDisplayText() {
        // Every take(4000) display truncation in a result panel is paired
        // with a full copyText in the same call.
        listOf(
            "ui/chat/components/ToolCallCard.kt",
            "ui/chat/components/BrowserToolCard.kt",
            "ui/chat/components/SubagentCard.kt",
            "ui/chat/components/PackageInstallCard.kt",
            "ui/github/PullRequestUi.kt",
            "ui/subagent/SubagentScreen.kt",
        ).forEach { path ->
            val text = source(path)
            assertFalse(
                "$path truncates display without full copy payload",
                text.contains("take(4000)") && !text.contains("copyText ="),
            )
        }
    }
}
