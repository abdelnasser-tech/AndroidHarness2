package com.androidharness.app.llm

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cached models.dev catalog parses and publishes from the IO
 * seam loadAsync uses, and a stale generation (a refresh landed
 * meanwhile) cannot overwrite the fresher catalog.
 */
class ModelsDevAsyncLoadTest {
    private val catalogJson = """
        {"testprov":{"id":"testprov","name":"Test Provider","api":"https://example.test/v1",
        "models":{"model-a":{"id":"model-a","reasoning":true,
        "limit":{"context":128000}}}}}
    """.trimIndent()

    @Test
    fun cachedCatalogLoadsAndPublishes() = runBlocking {
        val dir = Files.createTempDirectory("models-dev-test").toFile()
        try {
            val file = File(dir, "models-dev.json").apply { writeText(catalogJson) }
            val revisionBefore = ModelsDev.revision.value
            assertTrue(ModelsDev.loadCached(file, generation = currentGeneration()))
            assertEquals("Test Provider", ModelsDev.providers().firstOrNull()?.name)
            assertEquals(true, ModelsDev.entry("testprov", "model-a")?.reasoning)
            assertTrue(ModelsDev.revision.value > revisionBefore)
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
            dir.deleteRecursively()
        }
    }

    @Test
    fun staleGenerationDoesNotOverwrite() = runBlocking {
        val dir = Files.createTempDirectory("models-dev-test").toFile()
        try {
            val file = File(dir, "models-dev.json").apply { writeText(catalogJson) }
            ModelsDev.replaceForTesting(emptyMap())
            // replaceForTesting bumped the generation; an older load
            // completing late must not publish over it.
            assertFalse(ModelsDev.loadCached(file, generation = currentGeneration() - 1))
            assertTrue(ModelsDev.providers().isEmpty())
        } finally {
            ModelsDev.replaceForTesting(emptyMap())
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingCacheFileIsANoOp() = runBlocking {
        assertFalse(
            ModelsDev.loadCached(
                File("/nonexistent/models-dev.json"),
                generation = currentGeneration(),
            ),
        )
    }

    private fun currentGeneration(): Long {
        val field = ModelsDev::class.java.getDeclaredField("loadGeneration")
        field.isAccessible = true
        return field.getLong(ModelsDev)
    }
}
