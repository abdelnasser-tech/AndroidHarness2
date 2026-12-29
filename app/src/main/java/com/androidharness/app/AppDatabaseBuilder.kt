package com.androidharness.app

import androidx.room.Room
import com.androidharness.app.data.db.AppDatabase

/**
 * God-object slice: the Room database builder extracted verbatim from
 * AppContainer. The container keeps `db` at the same declaration
 * position (after screenshotPolicy, before images and every
 * repository that reads it) and only delegates here, so construction
 * order is unchanged and [AppContainer.appContext] is the same
 * constructor value the inline builder received. The migration list
 * and its order, the oversized-row sanitizer callback, and the
 * destructive-migration fallback for pre-v4 databases are
 * byte-identical — the migration list is the behavior.
 */

internal fun AppContainer.buildAppDatabase(): AppDatabase =
    StartupDeferral.timed("buildAppDatabase") { buildAppDatabaseTimed() }

private fun AppContainer.buildAppDatabaseTimed(): AppDatabase =
    Room.databaseBuilder(appContext, AppDatabase::class.java, "harness.db")
        .addMigrations(
            AppDatabase.MIGRATION_32_33, AppDatabase.MIGRATION_31_32, AppDatabase.MIGRATION_30_31, AppDatabase.MIGRATION_29_30, AppDatabase.MIGRATION_28_29, AppDatabase.MIGRATION_27_28, AppDatabase.MIGRATION_26_27, AppDatabase.MIGRATION_25_26, AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_23_24, AppDatabase.MIGRATION_22_23, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_19_20, AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6,
            AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8,
            AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18,
        )
        .addCallback(AppDatabase.OVERSIZED_ROW_SANITIZER)
        // Only kicks in when no migration path exists (pre-v4 databases);
        // the v4→v5 path above preserves sessions and usage totals.
        .fallbackToDestructiveMigration(true)
        .build()
