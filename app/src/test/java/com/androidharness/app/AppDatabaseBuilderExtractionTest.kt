package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the Room builder extraction slice: buildAppDatabase
 * lives in AppDatabaseBuilder.kt as an AppContainer extension, the
 * container only delegates at the same declaration position, and the
 * behavior-bearing parts — database name, the migration list in its
 * exact order, the oversized-row sanitizer callback, and the
 * destructive-migration fallback — moved verbatim. The migration
 * list is the behavior; no migration, prompt, or cache-prefix change
 * may ride along with the extraction.
 */
class AppDatabaseBuilderExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSamePosition() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("internal val db = buildAppDatabase()"))
        assertEquals(1, Regex("buildAppDatabase\\(\\)").findAll(app).count())
        // db keeps its declaration position: after screenshotPolicy,
        // before images and every repository that reads it.
        val policy = app.indexOf("val screenshotPolicy =")
        val db = app.indexOf("internal val db = buildAppDatabase()")
        val images = app.indexOf("val images = buildImages()")
        val images = app.indexOf("val images = ImageStore(appContext)")
        assertTrue(policy in 0 until db)
        assertTrue(db < images)
        assertFalse(app.contains("Room.databaseBuilder"))
        assertFalse(app.contains("MIGRATION_"))
        assertFalse(app.contains("OVERSIZED_ROW_SANITIZER"))
        assertFalse(app.contains("fallbackToDestructiveMigration"))
        assertFalse(app.contains("\"harness.db\""))
        assertFalse(app.contains("import androidx.room.Room"))
        assertFalse(app.contains("import com.androidharness.app.data.db.AppDatabase"))
    }

    @Test
    fun movedBuilderIsVerbatim() {
        val moved = source("AppDatabaseBuilder.kt")
        for (literal in listOf(
            "internal fun AppContainer.buildAppDatabase(): AppDatabase =",
            "Room.databaseBuilder(appContext, AppDatabase::class.java, \"harness.db\")",
            ".addMigrations(",
            ".addCallback(AppDatabase.OVERSIZED_ROW_SANITIZER)",
            "// Only kicks in when no migration path exists (pre-v4 databases);",
            "// the v4→v5 path above preserves sessions and usage totals.",
            ".fallbackToDestructiveMigration(true)",
            ".build()",
        )) {
            assertTrue(literal, moved.contains(literal))
        }
        // Builder chain order is the behavior: migrations, then the
        // sanitizer callback, then the fallback, then build.
        val chain = listOf(
            "Room.databaseBuilder", ".addMigrations(", ".addCallback(",
            ".fallbackToDestructiveMigration(true)", ".build()",
        ).map { moved.indexOf(it) }
        assertEquals(chain.sorted(), chain)
        assertTrue(chain.all { it >= 0 })
    }

    @Test
    fun migrationListAndOrderAreExact() {
        val moved = source("AppDatabaseBuilder.kt")
        val migrations = Regex("MIGRATION_(\\d+)_(\\d+)").findAll(moved)
            .map { it.value }.toList()
        assertEquals(
            listOf(
                "MIGRATION_31_32", "MIGRATION_30_31", "MIGRATION_29_30",
                "MIGRATION_28_29", "MIGRATION_27_28", "MIGRATION_26_27",
                "MIGRATION_25_26", "MIGRATION_24_25", "MIGRATION_23_24",
                "MIGRATION_22_23", "MIGRATION_21_22", "MIGRATION_20_21",
                "MIGRATION_19_20", "MIGRATION_18_19", "MIGRATION_4_5",
                "MIGRATION_5_6", "MIGRATION_6_7", "MIGRATION_7_8",
                "MIGRATION_8_9", "MIGRATION_9_10", "MIGRATION_10_11",
                "MIGRATION_11_12", "MIGRATION_12_13", "MIGRATION_13_14",
                "MIGRATION_14_15", "MIGRATION_15_16", "MIGRATION_16_17",
                "MIGRATION_17_18",
            ),
            migrations,
        )
    }
}
