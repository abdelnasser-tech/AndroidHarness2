package com.androidharness.app.llm

import com.androidharness.app.agent.ThinkingLevel
import com.androidharness.app.agent.ThinkingSpecs
import com.androidharness.app.core.ChatActivityPresentation
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.GenerationMetadata
import com.androidharness.app.core.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Meta reasoning is private: Chat Completions redacts reasoning_content to
 * empty for external callers, so a turn can bill thousands of reasoning
 * tokens with no readable text. Readable summaries exist only on Responses.
 * These tests pin both halves: every readable shape is surfaced, and the
 * opaque case is labeled with its token count instead of expanding blank.
 */
class ThoughtsEmptyTest {

    private val compat = OpenAiCompatProvider(OkHttpClient(), Json { ignoreUnknownKeys = true })
    private val responses = OpenAiResponsesProvider(OkHttpClient(), ProviderFactory.json)

    private fun parseChat(payload: String): List<StreamEvent> =
        compat.parseChunk(Json.parseToJsonElement(payload), LinkedHashMap(), HashMap())

    private fun thinking(events: List<StreamEvent>): List<String> =
        events.filterIsInstance<StreamEvent.ThinkingDelta>().map { it.text }

    @Test
    fun `redacted empty reasoning_content does not suppress reasoning_details`() {
        val out = parseChat(
            """{"choices":[{"delta":{"reasoning_content":"",
                "reasoning_details":[{"type":"reasoning.summary","summary":"Checked the folder first."},
                                     {"type":"reasoning.encrypted","data":"opaque-blob"}]}}]}""",
        )
        assertEquals(listOf("Checked the folder first."), thinking(out))
    }

    @Test
    fun `message shaped chunk surfaces reasoning and content`() {
        val out = parseChat(
            """{"choices":[{"message":{"role":"assistant","content":"Done",
                "reasoning_content":"Planned the edit."},"finish_reason":"stop"}]}""",
        )
        assertEquals(listOf("Planned the edit."), thinking(out))
        assertEquals(listOf("Done"), out.filterIsInstance<StreamEvent.TextDelta>().map { it.text })
    }

    @Test
    fun `reasoning typed content parts are thoughts not answer text`() {
        val out = parseChat(
            """{"choices":[{"delta":{"content":[
                {"type":"reasoning","text":"weighing options"},
                {"type":"text","text":"Answer"}]}}]}""",
        )
        assertEquals(listOf("weighing options"), thinking(out))
        assertEquals(listOf("Answer"), out.filterIsInstance<StreamEvent.TextDelta>().map { it.text })
    }

    @Test
    fun `responses summary done fills gaps without duplicating deltas`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val streamed = mutableMapOf<String, StringBuilder>()
        fun event(payload: String) =
            responses.parseEvent(ProviderFactory.json.parseToJsonElement(payload), acc, streamed)

        assertEquals(
            listOf("Checked "),
            thinking(event("""{"type":"response.reasoning_summary_text.delta","item_id":"rs_1","summary_index":0,"delta":"Checked "}""")),
        )
        // Done carries the full text; only the unstreamed remainder is new.
        assertEquals(
            listOf("the loader."),
            thinking(event("""{"type":"response.reasoning_summary_text.done","item_id":"rs_1","summary_index":0,"text":"Checked the loader."}""")),
        )
        // The finished item repeats the same summary; nothing is emitted twice.
        assertEquals(
            emptyList<String>(),
            thinking(event("""{"type":"response.output_item.done","item":{"type":"reasoning","id":"rs_1",
                "summary":[{"type":"summary_text","text":"Checked the loader."}],
                "encrypted_content":"opaque-blob"}}""")),
        )
    }

    @Test
    fun `responses repeated summary under new item id is not emitted twice`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val streamed = mutableMapOf<String, StringBuilder>()
        fun event(payload: String) =
            responses.parseEvent(ProviderFactory.json.parseToJsonElement(payload), acc, streamed)
        assertEquals(listOf("Checked the loader."), thinking(event(
            "{\"type\":\"response.reasoning_summary_text.done\",\"item_id\":\"rs_1\",\"summary_index\":0,\"text\":\"Checked the loader.\"}")))
        // Completed payload repeats it under a different item id and index;
        // only the genuinely new suffix of the cumulative part is emitted.
        assertEquals(listOf(" Then moved files."), thinking(event(
            "{\"type\":\"response.completed\",\"response\":{\"output\":[{\"type\":\"reasoning\",\"id\":\"rs_2\"," +
                "\"summary\":[{\"type\":\"summary_text\",\"text\":\"Checked the loader.\"}, " +
                "{\"type\":\"summary_text\",\"text\":\"Checked the loader. Then moved files.\"}]}]}}")))
    }

    @Test
    fun `responses item summary surfaces when no deltas streamed`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val out = responses.parseEvent(
            ProviderFactory.json.parseToJsonElement(
                """{"type":"response.completed","response":{"output":[
                    {"type":"reasoning","id":"rs_2",
                     "summary":[{"type":"summary_text","text":"Audited first, then moved files."}],
                     "encrypted_content":"opaque-blob"}],
                    "usage":{"input_tokens":10,"output_tokens":5,
                             "output_tokens_details":{"reasoning_tokens":8500}}}}""",
            ),
            acc,
        )
        assertEquals(listOf("Audited first, then moved files."), thinking(out))
        assertEquals(8500, out.filterIsInstance<StreamEvent.Usage>().single().reasoningTokens)
    }

    @Test
    fun `responses summary part done surfaces summary text`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val out = responses.parseEvent(
            ProviderFactory.json.parseToJsonElement(
                "{\"type\":\"response.reasoning_summary_part.done\",\"item_id\":\"rs_3\",\"summary_index\":0," +
                    "\"part\":{\"type\":\"summary_text\",\"text\":\"Checked the block state.\"}}"),
            acc,
        )
        assertEquals(listOf("Checked the block state."), thinking(out))
    }

    @Test
    fun `meta responses request asks for a readable summary at default effort`() {
        val config = ProviderConfig(
            "meta", "Meta", ProviderType.OPENAI_RESPONSES,
            "https://api.meta.ai/v1", "muse-ember-1.1",
        )
        val body = responses.buildRequestBody(
            config, "sys", listOf(ChatMessage(Role.USER, "hi")), emptyList(),
            RequestOptions(thinking = ThinkingLevel.MAX),
        )
        assertEquals("max", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals("detailed", body["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun `muse family effort levels run minimal to max with no off`() {
        for (model in listOf("muse-ember-1.1", "muse-wonder-1.0", "muse-spark-1.3")) {
            val spec = ThinkingSpecs.forModel(model)
            assertEquals(ThinkingSpecs.Style.EFFORT, spec.style)
            assertFalse(ThinkingLevel.OFF in spec.levels)
            assertTrue(ThinkingLevel.MINIMAL in spec.levels)
            assertTrue(ThinkingLevel.MAX in spec.levels)
            // Off (compaction) resolves to minimal, never effort "none".
            assertEquals(ThinkingLevel.MINIMAL, ThinkingSpecs.resolveLevel(ThinkingLevel.OFF, spec))
        }
    }

    @Test
    fun `opaque thought entry carries its reasoning token count`() {
        val messages = listOf(
            ChatMessage(
                Role.ASSISTANT, "Answer", thinking = "", id = "a",
                generation = GenerationMetadata(reasoningTokens = 8500,
                    state = com.androidharness.app.core.ProviderMessageState("p", "h", "m", "responses")),
            ),
        )
        val thought = ChatActivityPresentation.timeline(messages)
            .filterIsInstance<ChatActivityPresentation.Entry.Thought>().single()
        assertTrue(thought.opaque)
        assertEquals("responses", thought.format)
        assertEquals(8500, thought.reasoningTokens)
    }

    @Test
    fun `readable thought entry is not opaque`() {
        val messages = listOf(
            ChatMessage(
                Role.ASSISTANT, "Answer", thinking = "Real summary", id = "a",
                generation = GenerationMetadata(reasoningTokens = 8500),
            ),
        )
        val thought = ChatActivityPresentation.timeline(messages)
            .filterIsInstance<ChatActivityPresentation.Entry.Thought>().single()
        assertFalse(thought.opaque)
        assertEquals("Real summary", thought.text)
    }

    @Test
    fun `responses final answer text surfaces without deltas and never duplicates`() {
        val acc = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val reasoning = mutableMapOf<String, StringBuilder>()
        val text = mutableMapOf<String, StringBuilder>()
        fun event(payload: String) = responses.parseEvent(
            ProviderFactory.json.parseToJsonElement(payload), acc, reasoning, text)
        fun answers(events: List<StreamEvent>) =
            events.filterIsInstance<StreamEvent.TextDelta>().map { it.text }

        assertEquals(listOf("Sum"), answers(event(
            "{\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"content_index\":0,\"delta\":\"Sum\"}")))
        assertEquals(listOf("mary."), answers(event(
            "{\"type\":\"response.output_text.done\",\"item_id\":\"msg_1\",\"content_index\":0,\"text\":\"Summary.\"}")))
        // Completed output repeats the message; nothing emitted twice, and
        // reasoning summary text is not counted as answer text.
        val completed = event(
            "{\"type\":\"response.completed\",\"response\":{\"output\":[" +
                "{\"type\":\"reasoning\",\"id\":\"rs_9\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"thoughts\"}]}," +
                "{\"type\":\"message\",\"id\":\"msg_1\",\"content\":[{\"type\":\"output_text\",\"text\":\"Summary.\"}]}]}}")
        assertEquals(emptyList<String>(), answers(completed))
        assertEquals(listOf("thoughts"), thinking(completed))

        // No deltas at all: completed message text is the summary.
        val acc2 = LinkedHashMap<String, Triple<String, String, StringBuilder>>()
        val out = responses.parseEvent(ProviderFactory.json.parseToJsonElement(
            "{\"type\":\"response.completed\",\"response\":{\"output\":[" +
                "{\"type\":\"message\",\"id\":\"msg_2\",\"content\":[{\"type\":\"output_text\",\"text\":\"Only final text.\"}]}]}}"),
            acc2)
        assertEquals(listOf("Only final text."), answers(out))
    }
}
