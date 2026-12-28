package com.androidharness.app.tools

import org.junit.Assert.assertTrue
import org.junit.Test

class SharedPrefsXmlTest {
    @Test fun `parses text value and set`() {
        val out = SharedPrefsXml.render(
            """<map><string name="a">x&amp;y</string><int name="n" value="3"/><set name="s"><string>one</string></set></map>""")
        assertTrue(out.contains("a (string) = x&y"))
        assertTrue(out.contains("n (int) = 3"))
        assertTrue(out.contains("s (set) = [one]"))
    }
    @Test fun `malformed and doctype fall back to text`() {
        assertTrue(SharedPrefsXml.render("<map><string").contains("raw text fallback"))
        assertTrue(SharedPrefsXml.render("<!DOCTYPE map><map/>").contains("doctype refused"))
    }
}
