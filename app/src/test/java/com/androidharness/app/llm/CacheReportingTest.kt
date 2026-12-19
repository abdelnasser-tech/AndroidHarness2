package com.androidharness.app.llm

import org.junit.Assert.*
import org.junit.Test

class CacheReportingTest {
    private val provider = OpenAiCompatProvider(okhttp3.OkHttpClient(), ProviderFactory.json)
    private fun usage(extra: String): StreamEvent.Usage = provider.parseChunk(
        ProviderFactory.json.parseToJsonElement("""{"usage":{"prompt_tokens":100,"completion_tokens":5$extra},"choices":[]}"""),
        linkedMapOf(),
    ).filterIsInstance<StreamEvent.Usage>().single()

    @Test fun `omitted cache usage is unknown but explicit zero is a miss`() {
        assertFalse(usage("").cacheReported)
        val miss = usage(""", "prompt_tokens_details":{"cached_tokens":0}""")
        assertTrue(miss.cacheReported)
        assertEquals(0, miss.cachedInputTokens)
    }

    @Test fun `input tokens fallback and deepseek miss derive cached`() {
        val u = provider.parseChunk(ProviderFactory.json.parseToJsonElement(
            """{"usage":{"input_tokens":100,"output_tokens":5,"prompt_cache_miss_tokens":20},"choices":[]}"""),
            linkedMapOf()).filterIsInstance<StreamEvent.Usage>().single()
        assertEquals(100, u.inputTokens); assertEquals(80, u.cachedInputTokens); assertTrue(u.cacheReported)
    }

    @Test fun `responses top level cached alias and failed usage surfaced`() {
        val rp = OpenAiResponsesProvider(okhttp3.OkHttpClient(), ProviderFactory.json)
        val ok = rp.parseEvent(ProviderFactory.json.parseToJsonElement(
            """{"type":"response.completed","response":{"usage":{"input_tokens":100,"output_tokens":5,"cached_tokens":80}}}"""),
            linkedMapOf()).filterIsInstance<StreamEvent.Usage>().single()
        assertEquals(80, ok.cachedInputTokens); assertTrue(ok.cacheReported)
        val failed = rp.parseEvent(ProviderFactory.json.parseToJsonElement(
            """{"type":"response.failed","response":{"error":{"message":"boom"},"usage":{"input_tokens":100,"output_tokens":0,"cached_tokens":80}}}"""),
            linkedMapOf())
        assertEquals(80, failed.filterIsInstance<StreamEvent.Usage>().single().cachedInputTokens)
        assertTrue(failed.last() is StreamEvent.Failure)
    }

    @Test fun `gateway cache hit field is preserved`() {
        val hit = usage(""", "prompt_cache_hit_tokens":80""")
        assertTrue(hit.cacheReported)
        assertEquals(80, hit.cachedInputTokens)
    }
}
