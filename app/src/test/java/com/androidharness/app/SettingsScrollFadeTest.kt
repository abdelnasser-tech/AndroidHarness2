package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Source pin: Settings items render at full opacity immediately while
 * scrolling. The per-group entrance fade replayed from transparent as
 * groups entered the viewport (dim/blank frames mid-scroll), and scroll
 * motion blur smeared the list; neither may return to Settings lists.
 * Navigation transitions in SettingsScreen are separate and stay.
 */
class SettingsScrollFadeTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/ui/settings/$name").readText()

    @Test
    fun settingsListsHaveNoScrollFadeOrBlur() {
        for (name in listOf(
            "SettingsHome.kt", "SettingsScreen.kt", "SkillsScreen.kt",
            "SettingsExpressive.kt", "WebSearchSettings.kt", "StorageCleanupReview.kt",
        )) {
            val text = source(name)
            assertFalse(name, text.contains("settingsEntrance"))
            assertFalse(name, text.contains("motionBlur("))
        }
    }

    @Test
    fun settingsItemAnimationsDoNotFade() {
        for (name in listOf("CustomSections.kt", "BackupRestoreSheet.kt")) {
            val text = source(name)
            assertFalse(name, text.contains("animateItem()"))
            assertFalse(name, text.contains("animateItem(placementSpec"))
        }
    }
}
