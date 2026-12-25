package com.androidharness.app.ui.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins upstream vanilla QuestionCard structure, colors, and behavior
 * at compact chat scale. Exact upstream geometry (22sp title, 56dp
 * options/send, 40dp badge) read huge beside 14sp compact chat body
 * text even though QuestionCard, Type.kt, and ChatAppearance matched
 * upstream and no fontScale override exists. Do not redesign or add
 * chrome; do not restore the huge scale.
 */
class QuestionCardVanillaTest {
    private val card: String by lazy {
        val path = "src/main/java/com/androidharness/app/ui/chat/components/QuestionCard.kt"
        listOf(File(path), File("app/$path"), File("../$path"))
            .firstOrNull { it.exists() }?.readText()
            ?: error("source not found: $path")
    }

    private fun assertContains(needle: String) =
        assertTrue("missing vanilla pin: $needle", card.contains(needle))

    @Test fun `card shell and header stay vanilla`() {
        assertContains("CodeCard(accent = WorkState.Waiting, collapsedRadius = 24.dp)")
        assertContains("Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 14.dp)")
        assertContains("verticalArrangement = Arrangement.spacedBy(10.dp)")
        assertContains("Icons.Outlined.ChatBubbleOutline, size = 32.dp, showOutcome = false")
        assertContains("style = MaterialTheme.typography.labelMedium")
        assertContains("color = scheme.tertiary")
        assertContains("style = MaterialTheme.typography.bodySmall")
        // Question itself: emphasized title, selectable, heading semantics.
        assertContains("Text(question.question, style = MaterialTheme.typography.titleMediumEmphasized")
        assertContains("Modifier.semantics { heading() }")
    }

    @Test fun `radio options stay vanilla`() {
        assertContains("verticalArrangement = Arrangement.spacedBy(3.dp)")
        assertContains("val outer = 18.dp")
        assertContains("val inner = 6.dp")
        assertContains("if (checked) scheme.secondaryContainer else scheme.surfaceContainerLowest")
        assertContains(".heightIn(min = 48.dp)")
        assertContains(".padding(horizontal = 12.dp, vertical = 10.dp)")
        assertContains("horizontalArrangement = Arrangement.spacedBy(10.dp)")
        assertContains("role = Role.RadioButton")
        assertContains("role = Role.Checkbox")
        assertContains("Text(option, style = MaterialTheme.typography.bodyMedium")
        assertContains("color = if (checked) scheme.onSecondaryContainer else scheme.onSurface")
        // Choice mark geometry: 22dp box, 19dp ring, 13dp check.
        assertContains("Box(Modifier.size(22.dp), contentAlignment = Alignment.Center)")
        assertContains("Box(Modifier.size(19.dp).border(2.dp, ring")
        assertContains("Icon(Icons.Filled.Check, null, Modifier.size(13.dp), tint = scheme.onPrimary)")
    }

    @Test fun `recommended badge and auto-continue pill keep vanilla styling`() {
        // AH2 functional additions, present at fork base; semantics are not
        // this slice's to change, and neither is their look.
        assertContains(".background(MaterialTheme.colorScheme.tertiaryContainer, CircleShape)")
        assertContains(".padding(start = 6.dp, end = 9.dp, top = 3.dp, bottom = 3.dp)")
        assertContains("style = MaterialTheme.typography.labelSmall")
        assertContains("if (index in question.recommended) RecommendedBadge()")
        assertContains("Modifier.background(scheme.surfaceContainerHighest, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp)")
        assertContains("Icons.Outlined.Schedule, null, Modifier.size(16.dp)")
    }

    @Test fun `write your own and send button stay vanilla`() {
        assertContains("modifier = Modifier.heightIn(min = 40.dp)")
        assertContains("Icon(Icons.Outlined.Edit, null, Modifier.size(17.dp))")
        assertContains("shape = RoundedCornerShape(20.dp)")
        assertContains("maxLines = 4")
        assertContains("modifier = Modifier.size(48.dp)")
        assertContains("modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)")
        assertContains("contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)")
        assertContains("style = MaterialTheme.typography.titleSmall")
        assertContains("Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(20.dp)")
    }

    @Test fun `exact upstream render and no summary or redesign`() {
        // Upstream schema options are plain strings and upstream render
        // shows no description block, high-risk pill, or autocorrect drift.
        assertFalse(card.contains("question.descriptions"))
        assertFalse(card.contains("question_no_auto_continue"))
        assertFalse(card.contains("autoCorrectEnabled"))
        assertContains("keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)")
        // Explicitly rejected: a one-line summary / redesigned question UI.
        assertFalse(card.contains("summary", ignoreCase = true))
        assertFalse(card.contains("titleLargeEmphasized"))
        assertFalse(card.contains("heightIn(min = 56.dp)"))
        assertFalse(card.contains("Summary"))
        // Vanilla reading order: header, question, options, write-own,
        // auto-continue pill, send.
        val markers = listOf(
            "ui_question_for_you",
            "Text(question.question",
            "question.options.forEachIndexed",
            "ui_write_your_own_answer",
            "question_auto_continue",
            "ui_send_answer",
        )
        val positions = markers.map { card.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }
}
