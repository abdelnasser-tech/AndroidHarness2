package com.androidharness.app.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetaCacheOriginTest {
    @Test fun `equivalent spellings normalize to canonical`() {
        for (url in listOf(
            "https://api.meta.ai/v1",
            "https://api.meta.ai/v1/",
            "https://api.meta.ai:443/v1",
            "https://api.meta.ai:443/v1/",
            "HTTPS://API.META.AI/v1",
            "Https://Api.Meta.Ai/V1".replace("/V1", "/v1"),
            "  https://api.meta.ai/v1/  ",
        )) {
            assertEquals(url, MetaCacheOrigin.CANONICAL, MetaCacheOrigin.normalize(url))
            assertTrue(url, MetaCacheOrigin.isMeta(url))
            assertNull(url, MetaCacheOrigin.originWarning(url))
        }
        assertFalse(MetaCacheOrigin.needsNormalization("https://api.meta.ai/v1"))
        assertTrue(MetaCacheOrigin.needsNormalization("https://api.meta.ai/v1/"))
        assertTrue(MetaCacheOrigin.needsNormalization("HTTPS://API.META.AI:443/v1"))
    }

    @Test fun `near misses warn and get no meta treatment`() {
        for (url in listOf(
            "http://api.meta.ai/v1",
            "https://api.meta.ai:8443/v1",
            "https://api.meta.ai/v2",
            "https://api.meta.ai/",
            "https://api.meta.ai",
            "https://sub.api.meta.ai/v1",
            "https://api.meta.ai.example.com/v1",
            "https://api.meta.ai@gateway.example.com/v1",
            "https://user:pass@api.meta.ai/v1",
            "https://api.meta.ai/v1?key=1",
            "https://api.meta.ai/v1#frag",
        )) {
            assertNull("normalize $url", MetaCacheOrigin.normalize(url))
            assertFalse("isMeta $url", MetaCacheOrigin.isMeta(url))
            assertNotNull("originWarning $url", MetaCacheOrigin.originWarning(url))
        }
    }

    @Test fun `unrelated custom endpoints do not warn`() {
        for (url in listOf(
            "https://gateway.example.com/v1",
            "http://localhost:1234/v1",
            "https://api.openai.com/v1",
            "not a url",
            "",
        )) {
            assertNull(url, MetaCacheOrigin.originWarning(url))
            assertFalse(url, MetaCacheOrigin.isMeta(url))
        }
    }

    @Test fun `manual ember 1_0 and contributor models warn on meta only`() {
        val meta = "https://api.meta.ai/v1/"
        assertNotNull(MetaCacheOrigin.modelWarning(meta, "muse-ember-1.0"))
        assertNotNull(MetaCacheOrigin.modelWarning(meta, " Muse-Ember-1.0 "))
        assertNotNull(MetaCacheOrigin.modelWarning(meta, "muse-spark-1.3-contributor"))
        assertNotNull(MetaCacheOrigin.modelWarning(meta, "muse-spark-1.2-contributor"))
        assertNull(MetaCacheOrigin.modelWarning(meta, "muse-ember-1.1"))
        assertNull(MetaCacheOrigin.modelWarning(meta, "muse-spark-1.3"))
        assertNull(MetaCacheOrigin.modelWarning("https://gateway.example.com/v1", "muse-ember-1.0"))
    }
}
