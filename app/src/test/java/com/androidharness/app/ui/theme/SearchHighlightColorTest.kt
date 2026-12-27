package com.androidharness.app.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class SearchHighlightColorTest {

    private fun luminance(c: Color): Double {
        fun channel(v: Float): Double {
            val s = v.toDouble()
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    @Test
    fun `search highlight is red with readable white text`() {
        val bg = SearchHighlightBackground
        // Red-dominant, not amber/yellow (which has green near red).
        assertTrue(bg.red > 0.6f)
        assertTrue(bg.red > bg.green * 3)
        assertTrue(bg.red > bg.blue * 3)
        assertEquals(Color.White, SearchHighlightForeground)
        val contrast = (luminance(SearchHighlightForeground) + 0.05) /
            (luminance(bg) + 0.05)
        assertTrue("contrast $contrast", contrast >= 4.5)
    }
}
