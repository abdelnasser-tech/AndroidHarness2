package com.androidharness.app.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUaPolicyTest {
    private val defaultUa = "Mozilla/5.0 (Linux; Android 17; SM-S938U) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"

    @Test fun `desktop mode does not stick when switching back`() {
        assertEquals(BrowserUaPolicy.DESKTOP_UA,
            BrowserUaPolicy.resolve(1, defaultUa, isGoogle = false, cleanGoogleUa = true))
        assertEquals(defaultUa,
            BrowserUaPolicy.resolve(0, defaultUa, isGoogle = true, cleanGoogleUa = true))
        assertEquals("$defaultUa AndroidHarnessAgent/1.0",
            BrowserUaPolicy.resolve(2, defaultUa, isGoogle = true, cleanGoogleUa = true))
    }

    @Test fun `clean UA is gated to Google hosts`() {
        assertTrue(BrowserUaPolicy.isGoogleHost("www.google.com"))
        assertTrue(BrowserUaPolicy.isGoogleHost("google.com"))
        assertFalse(BrowserUaPolicy.isGoogleHost("example.com"))
        assertFalse(BrowserUaPolicy.isGoogleHost("notgoogle.com"))
        assertEquals("$defaultUa AndroidHarnessAgent/1.0",
            BrowserUaPolicy.resolve(0, defaultUa, isGoogle = false, cleanGoogleUa = true))
        assertEquals("$defaultUa AndroidHarnessAgent/1.0",
            BrowserUaPolicy.resolve(0, defaultUa, isGoogle = true, cleanGoogleUa = false))
    }

    @Test fun `nav detail drops query and fragment`() {
        assertEquals("https://www.google.com/search",
            BrowserUaPolicy.navDetail("https://www.google.com/search?q=secret+query&udm=50#top"))
        assertEquals("https://example.com/page",
            BrowserUaPolicy.navDetail("https://example.com/page"))
    }
}
