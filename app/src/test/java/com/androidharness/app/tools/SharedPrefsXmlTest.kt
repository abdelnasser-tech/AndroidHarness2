package com.androidharness.app.tools

import org.junit.Assert.assertFalse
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
    @Test fun `set values come from string children not set text`() {
        // Pretty-printed: the <set> element text is whitespace only.
        val out = SharedPrefsXml.render(
            """
            <map>
                <set name="included_folders">
                    <string>/storage/emulated/0/DCIM</string>
                    <string>/storage/emulated/0/Pictures</string>
                </set>
                <set name="empty_set">
                </set>
            </map>
            """.trimIndent())
        assertTrue(out, out.contains(
            "included_folders (set) = " +
                "[/storage/emulated/0/DCIM, /storage/emulated/0/Pictures]"))
        assertTrue(out, out.contains("empty_set (set) = []"))
    }

    @Test fun `ever_shown_folders is counts only at any size`() {
        val paths = (1..500).joinToString("") {
            "<string>/storage/emulated/0/folder$it</string>"
        }
        val out = SharedPrefsXml.render(
            "<map><set name=\"ever_shown_folders\">$paths</set></map>")
        assertTrue(out, out.contains(
            "ever_shown_folders (set) = count=500 (values omitted"))
        assertFalse(out, out.contains("folder1"))
        assertFalse(out, out.contains("/storage"))
        // Even a small history set stays count-only.
        val small = SharedPrefsXml.render(
            """<map><set name="ever_shown_folders"><string>/a</string></set></map>""")
        assertTrue(small, small.contains("count=1"))
        assertFalse(small, small.contains("/a"))
    }

    @Test fun `other large sets cap values with exact omitted count`() {
        val values = (1..35).joinToString("") { "<string>v$it</string>" }
        val out = SharedPrefsXml.render(
            "<map><set name=\"included_folders\">$values</set></map>")
        assertTrue(out, out.contains("v1"))
        assertTrue(out, out.contains("v20"))
        assertFalse(out, out.contains("v21"))
        assertTrue(out, out.contains("omitted 15 of 35 values"))
    }

    @Test fun `malformed and doctype fall back to text`() {
        assertTrue(SharedPrefsXml.render("<map><string").contains("raw text fallback"))
        assertTrue(SharedPrefsXml.render("<!DOCTYPE map><map/>").contains("doctype refused"))
    }
}
