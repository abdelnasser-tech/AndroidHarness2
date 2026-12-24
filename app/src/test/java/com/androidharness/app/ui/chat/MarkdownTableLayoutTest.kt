package com.androidharness.app.ui.chat

import com.androidharness.app.core.splitMarkdownTableRow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableLayoutTest {
    @Test
    fun `table copy preserves columns and blank cells for spreadsheet paste`() {
        assertEquals(
            "Name\tPrice\tNotes\nTea\t2\t\nCoffee\t3\tHot drink",
            tableAsTsv(listOf(
                listOf("Name", "Price", "Notes"),
                listOf("Tea", "2", ""),
                listOf("Coffee", "3", "Hot\n\tdrink"),
            )),
        )
        assertEquals("", tableAsTsv(emptyList()))
    }

    @Test
    fun `narrow columns share available space exactly`() {
        assertEquals(listOf(181, 180), markdownColumnWidths(listOf(40, 50), 361, 88, 280))
    }

    @Test
    fun `wide tables keep readable widths and long cells wrap at the cap`() {
        val widths = markdownColumnWidths(listOf(30, 900, 160), 360, 88, 280)
        assertEquals(listOf(88, 280, 160), widths)
        assertTrue(widths.sum() > 360)
    }

    @Test
    fun `escaped pipes cannot shift later columns`() {
        assertEquals(listOf("Pattern", "Meaning"), splitMarkdownTableRow("| Pattern | Meaning |"))
        assertEquals(listOf("a|b", "either"), splitMarkdownTableRow("| a\\|b | either |"))
        assertEquals(listOf("`a|b`", "either"), splitMarkdownTableRow("| `a\\|b` | either |"))
        assertEquals(listOf("one", "", "three"), splitMarkdownTableRow("one | | three"))
        assertEquals(listOf("one", "two|"), splitMarkdownTableRow("one | two\\|"))
    }

    @Test
    fun `only matching header and delimiter columns start tables`() {
        assertTrue(isTableStart(listOf("| Name | Price |", "| :--- | ---: |"), 0))
        assertFalse(isTableStart(listOf("| Name | Price |", "| --- |"), 0))
        assertFalse(isTableStart(listOf("| Name | Price |", "| ::: | --- |"), 0))
    }
    @Test fun `two column explanations wrap within the phone viewport`() {
        val widths = markdownColumnWidths(listOf(220, 900), 320, 88, 280)
        assertEquals(320, widths.sum())
        assertTrue(widths.all { it >= 88 })
        assertTrue(widths[1] > widths[0])
        assertEquals(listOf(360), markdownColumnWidths(listOf(900), 360, 88, 280))
    }

    @Test fun `large font minimums remain readable even if scrolling is required`() {
        val widths = markdownColumnWidths(listOf(600, 600), 260, 132, 280)
        assertTrue(widths.sum() > 260)
        assertTrue(widths.all { it >= 132 })
    }

}
