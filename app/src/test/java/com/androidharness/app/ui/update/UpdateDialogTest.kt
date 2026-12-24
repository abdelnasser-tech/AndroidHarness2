package com.androidharness.app.ui.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateDialogTest {
    @Test fun `release note links resolve against this repo not upstream`() {
        assertEquals(
            "https://github.com/abdelnasser-tech/AndroidHarness2/blob/main/CHANGELOG.md",
            resolveReleaseNoteUrl("CHANGELOG.md"),
        )
        assertEquals(
            "https://github.com/abdelnasser-tech/AndroidHarness2/blob/main/docs/notes.md",
            resolveReleaseNoteUrl("./docs/notes.md"),
        )
        assertEquals(
            "https://github.com/abdelnasser-tech/AndroidHarness2/blob/main/LICENSE",
            resolveReleaseNoteUrl("/LICENSE"),
        )
    }

    @Test fun `absolute links pass through and anchors go nowhere`() {
        assertEquals(
            "https://github.com/abdelnasser-tech/AndroidHarness2/releases/tag/v4.1-93",
            resolveReleaseNoteUrl("https://github.com/abdelnasser-tech/AndroidHarness2/releases/tag/v4.1-93"),
        )
        assertEquals("mailto:dev@example.com", resolveReleaseNoteUrl("mailto:dev@example.com"))
        assertNull(resolveReleaseNoteUrl("#whats-new"))
        assertNull(resolveReleaseNoteUrl("  "))
    }
}
