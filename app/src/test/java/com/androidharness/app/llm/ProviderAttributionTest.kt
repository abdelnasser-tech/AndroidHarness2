package com.androidharness.app.llm

import com.androidharness.app.data.BackupUsage
import com.androidharness.app.data.db.StatsUsagePojo
import com.androidharness.app.data.db.UsageEventEntity
import com.androidharness.app.ui.stats.statsSnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v33 provider attribution: legacy rows stored only the display name
 * (which the old aggregate code fed to a URL parser, always getting
 * null). These tests pin the migration contract: stored stable
 * id/key wins, legacy names attribute only when unambiguous, and
 * everything else stays honestly unknown.
 */
class ProviderAttributionTest {
    private val openai = ProviderConfig(
        "prov-openai", "OpenAI", ProviderType.OPENAI_COMPAT,
        "https://api.openai.com/v1", "gpt-5",
    )
    private val router = ProviderConfig(
        "prov-router", "OpenRouter", ProviderType.OPENAI_COMPAT,
        "https://openrouter.ai/api/v1", "openai/gpt-5",
    )
    private val plan = ProviderConfig(
        "chatgpt:acct-1", "ChatGPT · Personal", ProviderType.OPENAI_RESPONSES,
        "https://api.openai.com/v1", "gpt-5",
    )

    /** A pre-v33 row exactly as old installs hold it: name only. */
    private fun legacyRow(name: String) = UsageEventEntity(
        sessionId = "s1", providerName = name, model = "gpt-5",
        inputTokens = 1000, outputTokens = 100, cachedTokens = 900,
        createdAt = 1_700_000_000_000, cacheReported = true,
    )

    @Test
    fun `legacy row attributes id and key on unambiguous name`() {
        val row = legacyRow("OpenAI")
        val attribution = ModelsDev.resolveAttribution(
            row.providerId, row.providerKey, row.providerName, listOf(openai, router),
        )
        assertEquals("prov-openai", attribution.providerId)
        assertEquals("openai", attribution.providerKey)
    }

    @Test
    fun `legacy row with renamed or deleted provider stays unknown`() {
        val row = legacyRow("My Old Provider")
        val attribution = ModelsDev.resolveAttribution(
            row.providerId, row.providerKey, row.providerName, listOf(openai, router),
        )
        assertTrue(attribution.isUnknown)
        // A display name is not a URL and must never parse as one.
        assertNull(ModelsDev.providerKeyFor("OpenAI"))
    }

    @Test
    fun `duplicate names attribute key only when all agree`() {
        val secondOpenai = openai.copy(id = "prov-openai-2")
        val agree = ModelsDev.attributionForDisplayName(
            "OpenAI", listOf(openai, secondOpenai),
        )
        assertNull(agree.providerId)
        assertEquals("openai", agree.providerKey)

        val disagree = ModelsDev.attributionForDisplayName(
            "OpenAI", listOf(openai, openai.copy(id = "x", baseUrl = "https://openrouter.ai/api/v1")),
        )
        assertTrue(disagree.isUnknown)
    }

    @Test
    fun `stored attribution wins over later rename or deletion`() {
        // Provider renamed to "Renamed" and a different provider now
        // holds the old display name: history must not follow the name.
        val renamed = openai.copy(name = "Renamed")
        val impostor = router.copy(name = "OpenAI")
        val attribution = ModelsDev.resolveAttribution(
            "prov-openai", "openai", "OpenAI", listOf(renamed, impostor),
        )
        assertEquals("prov-openai", attribution.providerId)
        assertEquals("openai", attribution.providerKey)
    }

    @Test
    fun `partial stored attribution does not borrow from same-named provider`() {
        val attribution = ModelsDev.resolveAttribution(
            "prov-openai", null, "OpenAI", listOf(openai, router),
        )
        assertEquals("prov-openai", attribution.providerId)
        assertNull(attribution.providerKey)
    }

    @Test
    fun `chatgpt plan rows keep id and never an api catalog key`() {
        val legacy = ModelsDev.attributionForDisplayName(plan.name, listOf(plan, openai))
        assertEquals("chatgpt:acct-1", legacy.providerId)
        assertNull(legacy.providerKey)

        val written = ModelsDev.attributionForWrite("chatgpt:acct-1", "openai")
        assertEquals("chatgpt:acct-1", written.providerId)
        assertNull(written.providerKey)

        assertTrue(ModelsDev.isPlanUsage("chatgpt:acct-1", "Anything"))
        assertTrue(ModelsDev.isPlanUsage(null, "ChatGPT · Personal"))
        assertFalse(ModelsDev.isPlanUsage("prov-openai", "ChatGPT · Personal"))
        assertFalse(ModelsDev.isPlanUsage(null, "OpenAI"))
    }

    @Test
    fun `write sanitizers reject names urls and junk as unknown`() {
        assertNull(ModelsDev.sanitizedProviderKey("OpenAI"))
        assertNull(ModelsDev.sanitizedProviderKey("https://api.openai.com/v1"))
        assertNull(ModelsDev.sanitizedProviderKey(""))
        assertNull(ModelsDev.sanitizedProviderKey(null))
        assertEquals("openrouter", ModelsDev.sanitizedProviderKey(" openrouter "))
        assertEquals("kimi-code-plan-cn", ModelsDev.sanitizedProviderKey("kimi-code-plan-cn"))

        assertNull(ModelsDev.sanitizedProviderId("  "))
        assertNull(ModelsDev.sanitizedProviderId("bad\u0001id"))
        assertNull(ModelsDev.sanitizedProviderId("x".repeat(257)))
        assertEquals("prov-openai", ModelsDev.sanitizedProviderId(" prov-openai "))
    }

    @Test
    fun `migration 32 to 33 is additive only`() {
        val statements = mutableListOf<String>()
        val db = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args[0] as String
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as androidx.sqlite.db.SupportSQLiteDatabase
        val migration = com.androidharness.app.data.db.AppDatabase.MIGRATION_32_33
        assertEquals(32, migration.startVersion)
        assertEquals(33, migration.endVersion)
        migration.migrate(db)
        assertEquals(
            listOf(
                "ALTER TABLE usage_events ADD COLUMN providerId TEXT",
                "ALTER TABLE usage_events ADD COLUMN providerKey TEXT",
            ),
            statements,
        )
        assertTrue(statements.none {
            it.contains("DROP") || it.contains("DELETE") || it.contains("UPDATE")
        })
    }

    @Test
    fun `stats grouping keeps legacy unknown separate from attributed`() {
        val attributed = StatsUsagePojo(
            "s1", "OpenAI", "gpt-5", 1000, 100, 900, 0, 1,
            providerId = "prov-openai", providerKey = "openai",
        )
        val legacy = StatsUsagePojo("s1", "OpenAI", "gpt-5", 500, 50, 0, 0, 1)
        val sameAgain = attributed.copy(inputTokens = 2000, requests = 2)
        val models = statsSnapshot(listOf(attributed, legacy, sameAgain)).byModel
        assertEquals(2, models.size)
        val known = models.single { it.providerKey == "openai" }
        assertEquals(3000L, known.inputTokens)
        assertEquals("prov-openai", known.providerId)
        val unknown = models.single { it.providerKey == null }
        assertEquals(500L, unknown.inputTokens)
        assertNull(unknown.providerId)
    }

    @Test
    fun `old backup archive without attribution decodes as unknown`() {
        val oldJson = """
            {"providerName":"OpenAI","model":"gpt-5","inputTokens":10,
             "outputTokens":2,"createdAt":1700000000000}
        """.trimIndent()
        val decoded = Json { ignoreUnknownKeys = true }
            .decodeFromString(BackupUsage.serializer(), oldJson)
        assertNull(decoded.providerId)
        assertNull(decoded.providerKey)
    }
}
