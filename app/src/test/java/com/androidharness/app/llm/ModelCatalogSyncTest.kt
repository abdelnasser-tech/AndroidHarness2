package com.androidharness.app.llm

import com.androidharness.app.data.AppSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogSyncTest {
    private val now = 1_800_000_000_000L

    @Test fun newModelAddedVisibleWithFirstSeenStamp() {
        val previous = listOf(ModelEntry("muse-ember-1.1"))
        val fetched = listOf(ModelEntry("muse-ember-1.1"), ModelEntry("muse-ember-1.2"))
        val merged = ModelCatalogSync.merge(previous, fetched, setOf("muse-ember-1.1"), now)
        assertEquals(listOf("muse-ember-1.1", "muse-ember-1.2"), merged.map { it.id })
        assertNull(merged[0].firstSeenAtEpochMs)
        assertEquals(now, merged[1].firstSeenAtEpochMs)
        assertTrue(merged[1].isNew(now))
        assertFalse(merged[1].unavailable)
    }

    @Test fun firstFetchDoesNotBadgeEveryModelNew() {
        val merged = ModelCatalogSync.merge(
            emptyList(), listOf(ModelEntry("a"), ModelEntry("b")), emptySet(), now,
        )
        assertTrue(merged.all { it.firstSeenAtEpochMs == null })
    }

    @Test fun unknownMetaModelStillAdded() {
        val previous = listOf(ModelEntry("muse-spark-1.3"))
        val fetched = listOf(ModelEntry("muse-spark-1.3"), ModelEntry("muse-wonder-2.0"))
        val merged = ModelCatalogSync.merge(previous, fetched, emptySet(), now)
        assertEquals("muse-wonder-2.0", merged.last().id)
        assertFalse(merged.last().unavailable)
    }

    @Test fun removedBoundModelKeptUnavailableIndefinitely() {
        val previous = listOf(ModelEntry("bound"), ModelEntry("other"))
        val fetched = listOf(ModelEntry("other"))
        val merged = ModelCatalogSync.merge(previous, fetched, setOf("bound"), now)
        val bound = merged.first { it.id == "bound" }
        assertTrue(bound.unavailable)
        assertEquals(now, bound.unavailableSinceEpochMs)
        // Still kept a year later because it is bound.
        val later = ModelCatalogSync.merge(
            merged, fetched, setOf("bound"), now + 365L * 24 * 60 * 60 * 1000,
        )
        assertTrue(later.any { it.id == "bound" && it.unavailable })
    }

    @Test fun removedUnboundModelMarkedThenPrunedAfterRetention() {
        val previous = listOf(ModelEntry("gone"), ModelEntry("kept"))
        val fetched = listOf(ModelEntry("kept"))
        val merged = ModelCatalogSync.merge(previous, fetched, emptySet(), now)
        assertTrue(merged.first { it.id == "gone" }.unavailable)
        val later = ModelCatalogSync.merge(
            merged, fetched, emptySet(),
            now + ModelCatalogSync.UNBOUND_UNAVAILABLE_RETENTION_MS + 1,
        )
        assertFalse(later.any { it.id == "gone" })
        assertTrue(later.any { it.id == "kept" })
    }

    @Test fun reappearingModelClearsUnavailable() {
        val previous = listOf(
            ModelEntry("back", unavailable = true, unavailableSinceEpochMs = now - 1000),
        )
        val merged = ModelCatalogSync.merge(previous, listOf(ModelEntry("back")), emptySet(), now)
        assertFalse(merged.single().unavailable)
        assertNull(merged.single().unavailableSinceEpochMs)
    }

    @Test fun duplicatesDedupedAndOrderAndUserMetadataPreserved() {
        val previous = listOf(
            ModelEntry("b", note = "my note", displayName = "Bee"),
            ModelEntry("a"),
        )
        val fetched = listOf(
            ModelEntry("a", contextTokens = 100),
            ModelEntry("b"),
            ModelEntry("b", contextTokens = 200),
            ModelEntry("c"),
            ModelEntry("c"),
        )
        val merged = ModelCatalogSync.merge(previous, fetched, emptySet(), now)
        assertEquals(listOf("b", "a", "c"), merged.map { it.id })
        assertEquals("my note", merged[0].note)
        assertEquals("Bee", merged[0].displayName)
        assertEquals(200L, merged[0].contextTokens)
    }

    @Test fun staleAndBackoffPolicy() {
        assertTrue(ModelCatalogSync.isStale(null, now, 6))
        val fresh = CatalogSyncState(lastSuccessEpochMs = now - 60_000)
        assertFalse(ModelCatalogSync.isStale(fresh, now, 6))
        val old = CatalogSyncState(lastSuccessEpochMs = now - 7L * 60 * 60 * 1000)
        assertTrue(ModelCatalogSync.isStale(old, now, 6))
        val failed = ModelCatalogSync.onFailure(fresh, now, "HTTP 429", 429)
        assertEquals(fresh.lastSuccessEpochMs, failed.lastSuccessEpochMs)
        assertTrue(ModelCatalogSync.inBackoff(failed, now + 30L * 60 * 1000))
        assertFalse(ModelCatalogSync.inBackoff(failed, now + 61L * 60 * 1000))
        val recovered = ModelCatalogSync.onSuccess(failed, now + 1000)
        assertNull(recovered.lastError)
        assertEquals(0, recovered.consecutiveFailures)
    }

    @Test fun autoRefreshSettingsSurviveBackupRoundTrip() {
        val json = Json { ignoreUnknownKeys = true }
        val settings = AppSettings(modelAutoRefreshEnabled = false, modelAutoRefreshIntervalHours = 12)
        val restored = json.decodeFromString(
            AppSettings.serializer(),
            json.encodeToString(AppSettings.serializer(), settings),
        )
        assertFalse(restored.modelAutoRefreshEnabled)
        assertEquals(12, restored.modelAutoRefreshIntervalHours)
        // Older backups without the fields decode to defaults.
        val legacy = json.decodeFromString(AppSettings.serializer(), "{}")
        assertTrue(legacy.modelAutoRefreshEnabled)
        assertEquals(6, legacy.modelAutoRefreshIntervalHours)
    }
}
