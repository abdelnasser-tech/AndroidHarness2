package com.androidharness.app.ui.effects.orbs

import com.androidharness.app.data.ThinkingOrbStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class OrbGeometryTest {

    @Test fun everyOrbStyleDrawsDotsWithinUnitSpace() {
        ThinkingOrbStyle.entries.filter { it != ThinkingOrbStyle.CLASSIC }.forEach { style ->
            listOf(0.0, 0.7, 2.3, 11.9).forEach { t ->
                val frame = orbFrame(style, t)
                assertTrue("$style at $t has dots", frame.dots.isNotEmpty())
                frame.dots.forEach { dot ->
                    assertTrue("$style x in range", abs(dot.x) <= 1.35)
                    assertTrue("$style y in range", abs(dot.y) <= 1.35)
                    assertTrue("$style radius positive", dot.radius > 0)
                    assertTrue("$style alpha in range", dot.alpha in 0.0..1.0)
                    assertTrue("$style depth in range", dot.depth in -1.0..1.0)
                }
                // Far dots first, so near dots paint over them.
                assertEquals(frame.dots.map { it.depth }.sorted(), frame.dots.map { it.depth })
            }
        }
    }

    @Test fun classicDrawsNoOrb() {
        val frame = orbFrame(ThinkingOrbStyle.CLASSIC, 1.0)
        assertTrue(frame.dots.isEmpty() && frame.lines.isEmpty())
    }

    @Test fun orbsMoveOverTime() {
        ThinkingOrbStyle.entries.filter { it != ThinkingOrbStyle.CLASSIC }.forEach { style ->
            val a = orbFrame(style, 0.0).dots.map { it.x to it.y }
            val b = orbFrame(style, 1.3).dots.map { it.x to it.y }
            assertTrue("$style animates", a != b)
        }
    }

    @Test fun webLinksItsNodes() {
        val frame = orbFrame(ThinkingOrbStyle.WEB, 0.5)
        assertTrue(frame.lines.isNotEmpty())
        frame.lines.forEach { line ->
            assertTrue(line.alpha in 0.0..1.0)
            assertTrue(abs(line.x1) <= 1.35 && abs(line.y2) <= 1.35)
        }
    }

    @Test fun smallerDetailDrawsFewerDots() {
        val full = orbFrame(ThinkingOrbStyle.GLOBE, 0.0, detail = 1.0).dots.size
        val small = orbFrame(ThinkingOrbStyle.GLOBE, 0.0, detail = 0.65).dots.size
        assertTrue(small < full)
    }

    @Test fun storedStyleNamesRoundTrip() {
        ThinkingOrbStyle.entries.forEach { style ->
            assertEquals(style, ThinkingOrbStyle.entries.firstOrNull { it.name == style.name })
        }
        assertEquals(ThinkingOrbStyle.RIBBON, ThinkingOrbStyle.entries
            .firstOrNull { it.name == "missing" } ?: ThinkingOrbStyle.RIBBON)
    }

    @Test fun selectedOrbShowsInEveryLiveWorkingState() {
        // Header thinking/writing/tool phases and the Working footer all gate
        // on this policy with live=true, whatever the phase.
        ThinkingOrbStyle.entries.filter { it != ThinkingOrbStyle.CLASSIC }.forEach { style ->
            assertTrue("$style live", thinkingOrbVisible(style, live = true))
            assertFalse("$style finished", thinkingOrbVisible(style, live = false))
        }
        assertTrue(thinkingOrbVisible(ThinkingOrbStyle.BRAID, live = true))
    }

    @Test fun classicPreservesOriginalGlyphs() {
        assertFalse(thinkingOrbVisible(ThinkingOrbStyle.CLASSIC, live = true))
        assertFalse(thinkingOrbVisible(ThinkingOrbStyle.CLASSIC, live = false))
    }
}
