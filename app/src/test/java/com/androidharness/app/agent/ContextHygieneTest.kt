package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextHygieneTest {
    @Test fun evictedAndUnsupportedToolImagesNeverRetainATrueAttachmentClaim() {
        val tool = ChatMessage(Role.TOOL, "{\"ok\":true,\"image_attached\":true,\"image_id\":\"img_one\"}",
            toolName = "view_chat_image", imageData = listOf(ImageData("image/png", "first")),
            images = listOf(ImageRef("one.png", "image/png")))
        val evicted = ContextHygiene.shrinkToolResults(listOf(tool), maxImages = 0).single()
        assertTrue(evicted.isError); assertTrue(evicted.text.contains("\"image_attached\":false"))
        assertTrue(evicted.text.contains("not_in_current_context")); assertTrue(evicted.imageData.isEmpty())
        // Idempotent on the already-shrunk working copy, stamp included.
        assertEquals(evicted, ContextHygiene.shrinkToolResults(listOf(evicted), maxImages = 0).single())
        val unsupported = ContextHygiene.stripImages(listOf(tool)).single()
        assertTrue(unsupported.isError); assertTrue(unsupported.text.contains("images_disabled"))
        assertTrue(unsupported.text.contains("\"image_attached\":false"))
        assertTrue(tool.text.contains("\"image_attached\":true"))
    }

    @Test fun newestToolBatchImagesAllReachTheNextRequestAndStayFrozen() {
        val calls = (1..4).map { com.androidharness.app.core.ToolCallData("image-$it", "view_chat_image", "{}") }
        val history = listOf(ChatMessage(Role.ASSISTANT, toolCalls = calls)) + calls.map {
            ChatMessage(Role.TOOL, "{\"ok\":true,\"image_attached\":true}", toolCallId = it.id,
                toolName = it.name, imageData = listOf(ImageData("image/png", it.id)),
                images = listOf(ImageRef("${it.id}.png", "image/png")))
        }
        val current = ContextHygiene.shrinkToolResults(history)
        assertEquals(4, current.sumOf { it.imageData.size })
        assertTrue(current.drop(1).all { !it.isError && it.text.contains("\"image_attached\":true") })
        // Frozen exemption: the final answer and a later text-only user
        // message do not end the batch exemption, so bytes already sent
        // do not flip out of the prefix between turns.
        val later = ContextHygiene.shrinkToolResults(history +
            ChatMessage(Role.ASSISTANT, "Finished inspecting") +
            ChatMessage(Role.USER, "thanks"))
        assertEquals(4, later.sumOf { it.imageData.size })
        assertEquals(current.map { it.text }, later.dropLast(2).map { it.text })
    }

    @Test fun everyPhotoInTheNewestPhotoMessageIsSentAndExemptionIsFrozen() {
        fun photos(n: Int, tag: String) = (1..n).map { ImageData("image/png", "$tag-$it") }
        fun refs(n: Int, tag: String) = (1..n).map { ImageRef("$tag-$it.png", "image/png") }
        val older = ChatMessage(Role.USER, "earlier", imageData = photos(3, "old"), images = refs(3, "old"))
        val reply = ChatMessage(Role.ASSISTANT, "seen")
        val newest = ChatMessage(Role.USER, "describe these", imageData = photos(5, "new"), images = refs(5, "new"))
        val prepared = ContextHygiene.shrinkToolResults(listOf(older, reply, newest))
        assertEquals(5, prepared.last().imageData.size)
        // Exempt photos do not consume the older quota, and the older
        // pool is below one eviction step, so nothing already sent is
        // rewritten to make room.
        assertEquals(3, prepared.first().imageData.size)
        // Tool steps inside the same turn still carry every photo.
        val call = com.androidharness.app.core.ToolCallData("t1", "shell", "{}")
        val midTurn = ContextHygiene.shrinkToolResults(listOf(newest, ChatMessage(Role.ASSISTANT, toolCalls = listOf(call)),
            ChatMessage(Role.TOOL, "ok", toolCallId = "t1", toolName = "shell")))
        assertEquals(5, midTurn.first().imageData.size)
        // A later text-only user message does not end the exemption.
        val nextTurn = ContextHygiene.shrinkToolResults(listOf(older, reply, newest,
            ChatMessage(Role.ASSISTANT, "done"), ChatMessage(Role.USER, "and now this")))
        assertEquals(5, nextTurn[2].imageData.size)
        assertEquals(prepared.map { it.text to it.imageData.size },
            nextTurn.dropLast(2).map { it.text to it.imageData.size })
    }

    @Test
    fun `recent tool results stay intact`() {
        val history = (1..3).map { i ->
            ChatMessage(role = Role.TOOL, text = "full-$i-" + "x".repeat(2000), toolCallId = "c$i", toolName = "shell")
        }
        val out = ContextHygiene.shrinkToolResults(history)
        out.forEach { assertFalse(it.text.contains("truncated")) }
        assertEquals(history[0].text, out[0].text)
    }

    private fun dump(i: Int, chars: Int = 20_000) = ChatMessage(
        role = Role.TOOL, text = "dump-$i-" + "x".repeat(chars),
        toolCallId = "c$i", toolName = "shell",
    )

    @Test
    fun `stale shrink is fold only below hard ceiling`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        // Seven stale dumps of about 16k excess each stay under the
        // 120k high water mark: nothing is rewritten at all.
        val below = ContextHygiene.shrinkToolResults((1..7).map { dump(it) } + recent)
        assertEquals(0, below.count { it.text.contains("truncated") })
        // The eighth crosses it, but maximum cache wins over the
        // hygiene schedule: a warm turn boundary rewrites nothing.
        val boundary = ContextHygiene.shrinkToolResults((1..8).map { dump(it) } + recent)
        assertEquals(0, boundary.count { it.text.contains("truncated") })
        // On a compaction fold the same batch truncates the oldest
        // five, leaving about 48k stale excess near low water.
        val above = ContextHygiene.shrinkToolResults((1..8).map { dump(it) } + recent,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(5, above.count { it.text.contains("truncated") })
        assertTrue(above[0].text.contains("read_tool_output"))
        assertTrue(above[0].text.contains("tool_call_id=\"c1\""))
        assertTrue(above[0].text.startsWith("dump-1-"))
        assertEquals("keep-1", above[8].text)
    }

    @Test
    fun `fold truncation replays on db reload instead of resurrecting`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val history = (1..8).map { dump(it) } + recent +
            ChatMessage(Role.ASSISTANT, "done") + ChatMessage(Role.USER, "next")
        // The compaction fold truncates the oldest five in the
        // working copy; the DB still holds the full dumps.
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(5, folded.count { it.text.contains("[truncated") })
        val keys = ContextHygiene.truncatedToolKeys(folded)
        // Legacy occurrence key plus occurrence-free content key each.
        assertEquals(10, keys.size)
        // Next turn / restart: history reloads full from the DB and
        // the fold-only gate rewrites nothing, so without replay the
        // dumps resurrect at their old indices (device msg[8] TOOL).
        val reloaded = ContextHygiene.shrinkToolResults(history)
        assertEquals(0, reloaded.count { it.text.contains("[truncated") })
        // With the persisted boundary replayed, the sent bytes are
        // exactly the folded bytes, appends aside.
        val replayed = ContextHygiene.shrinkToolResults(
            history + ChatMessage(Role.USER, "and another"),
            replayTruncatedKeys = keys)
        assertEquals(folded.map { it.text }, replayed.dropLast(1).map { it.text })
        // A different result under a recycled call id does not replay.
        val recycled = history.mapIndexed { index, message ->
            if (index == 0) message.copy(text = "other-" + "y".repeat(20_000)) else message
        }
        val notReplayed = ContextHygiene.shrinkToolResults(
            recycled, replayTruncatedKeys = keys)
        assertFalse(notReplayed[0].text.contains("[truncated"))
        assertEquals(4, notReplayed.count { it.text.contains("[truncated") })
    }

    @Test
    fun `stale truncation never splits surrogate pairs and replays identically`() {
        // Odd prefix shifts pair parity so exactly one of the head /
        // tail cuts would split a pair at any keep size.
        val emojiDump = ChatMessage(role = Role.TOOL,
            text = "x" + "\uD83D\uDE42".repeat(10_000),
            toolCallId = "c1", toolName = "shell")
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val history = listOf(emojiDump) + (2..8).map { dump(it) } + recent +
            ChatMessage(Role.USER, "next")
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                policyEvictionAllowed = true, compactionFoldAvailable = true))
        val truncated = folded[0].text
        assertTrue(truncated.contains("[truncated"))
        for (i in truncated.indices) {
            if (truncated[i].isHighSurrogate()) {
                assertTrue(i + 1 < truncated.length && truncated[i + 1].isLowSurrogate())
            }
            if (truncated[i].isLowSurrogate()) {
                assertTrue(i > 0 && truncated[i - 1].isHighSurrogate())
            }
        }
        // Replay from the full DB text reproduces the sent bytes.
        val keys = ContextHygiene.truncatedToolKeys(folded)
        val replayed = ContextHygiene.shrinkToolResults(history, replayTruncatedKeys = keys)
        assertEquals(folded.map { it.text }, replayed.map { it.text })
    }

    @Test
    fun `truncation replay survives compaction slicing renumbering`() {
        // Null call ids: occurrence is the only legacy disambiguator,
        // and compaction slicing renumbers it. The retained tail must
        // still replay exactly the truncated set last sent, or the
        // full dump resurrects at its tail index (device msg[399]).
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolName = "grep")
        }
        val history = (1..8).map { i ->
            ChatMessage(role = Role.TOOL, text = "dump-$i-" + "x".repeat(20_000),
                toolName = "shell")
        } + recent + ChatMessage(Role.USER, "next")
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(5, folded.count { it.text.contains("[truncated") })
        val keys = ContextHygiene.truncatedToolKeys(folded)
        // Slice away the first three (summarized) results: occurrences
        // of the retained truncated pair shift from 3,4 to 0,1.
        val sliced = history.drop(3)
        val replayed = ContextHygiene.shrinkToolResults(
            sliced, replayTruncatedKeys = keys)
        assertEquals(folded.drop(3).map { it.text }, replayed.map { it.text })
        // Content key still refuses a different result of same length.
        val swapped = sliced.mapIndexed { index, message ->
            if (index == 0) message.copy(text = "dump-9-" + "y".repeat(20_000))
            else message
        }
        val notReplayed = ContextHygiene.shrinkToolResults(
            swapped, replayTruncatedKeys = keys)
        assertFalse(notReplayed[0].text.contains("[truncated"))
    }

    @Test
    fun `batch removal is quantized to high low spans`() {
        val high = ContextHygiene.STALE_HIGH_WATER_CHARS
        val low = ContextHygiene.STALE_LOW_WATER_CHARS
        assertEquals(0L, ContextHygiene.batchRemoval(high, high, low))
        assertEquals(high - low, ContextHygiene.batchRemoval(high + 1, high, low))
        assertEquals(high - low, ContextHygiene.batchRemoval(high + (high - low), high, low))
        assertEquals(2 * (high - low), ContextHygiene.batchRemoval(high + (high - low) + 1, high, low))
    }

    @Test
    fun `stale thresholds scale with the context window`() {
        // Legacy pair for unknown and small windows.
        assertEquals(120_000L, ContextHygiene.staleHighWaterChars(0))
        assertEquals(120_000L, ContextHygiene.staleHighWaterChars(128_000))
        // 1M window: 600k high, 200k low, one 400k span per batch.
        assertEquals(600_000L, ContextHygiene.staleHighWaterChars(1_000_000))
        assertEquals(200_000L, ContextHygiene.staleLowWaterChars(1_000_000))
        // Capped so stale output stays bounded on huge windows.
        assertEquals(800_000L, ContextHygiene.staleHighWaterChars(4_000_000))
        // The device shape: eight 20k dumps crossed the old 120k mark
        // and batched twice in three requests. At 1M context the same
        // history rewrites nothing.
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val history = (1..8).map { dump(it) } + recent
        val scaled = ContextHygiene.shrinkToolResults(history, contextTokens = 1_000_000)
        assertEquals(0, scaled.count { it.text.contains("truncated") })
        assertEquals(history.map { it.text }, scaled.map { it.text })
    }

    @Test
    fun `truncation defers at every boundary below the hard ceiling`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        // Crosses the legacy high water mark, far below 3x it:
        // mid-turn and turn-boundary passes both rewrite nothing.
        // Only the compaction fold runs the batch.
        val history = (1..8).map { dump(it) } + recent
        val midTurn = ContextHygiene.shrinkToolResults(history, deferToolTruncation = true)
        assertEquals(0, midTurn.count { it.text.contains("truncated") })
        val boundary = ContextHygiene.shrinkToolResults(midTurn)
        assertEquals(0, boundary.count { it.text.contains("truncated") })
        val folded = ContextHygiene.shrinkToolResults(boundary,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(5, folded.count { it.text.contains("truncated") })
        // Past the hard ceiling the batch runs even mid-turn, so
        // context or request size stays bounded.
        val huge = (1..30).map { dump(it) } + recent
        val forced = ContextHygiene.shrinkToolResults(huge, deferToolTruncation = true)
        assertTrue(forced.count { it.text.contains("truncated") } > 0)
    }

    /** A result already shrunk by an earlier fold: marker excess 16,007, present excess zero. */
    private fun truncatedDump(i: Int) = ChatMessage(
        role = Role.TOOL,
        text = "dump-" + i + "-" + "x".repeat(1_000) +
            "\n[truncated 16007 chars of tool output. Use read_tool_output with " +
            "tool_call_id=\"c" + i + "\" and offset/limit to retrieve omitted text.]\n" +
            "x".repeat(1_000),
        toolCallId = "c" + i, toolName = "shell",
    )

    @Test
    fun `already truncated excess never reopens the warm truncation gate`() {
        // Device shape: history change at msg[223](TOOL), count
        // 238->241, 6,546 uncached. Twenty-nine fold-truncated
        // results carry about 464k marker excess, past the 360k
        // legacy hard ceiling on their own. Counting that
        // already-removed total kept the warm gate open forever:
        // as appends pushed previous-turn dumps out of the recent
        // window, each quantized span crossing truncated the next
        // aging dump near the tail, although present stale excess
        // never passed about 96k. Present-only gate: every append
        // round leaves the sent prefix byte-identical.
        val present = (101..106).map { dump(it) }
        var history = listOf(ChatMessage(Role.USER, "start")) +
            (1..29).map { truncatedDump(it) } + present +
            listOf(ChatMessage(Role.ASSISTANT, "done"), ChatMessage(Role.USER, "next"))
        val sent = ContextHygiene.shrinkToolResults(history)
        assertEquals(history.map { it.text }, sent.map { it.text })
        for (round in 1..3) {
            val calls = (1..2).map {
                com.androidharness.app.core.ToolCallData(
                    "r" + round + "-" + it, "shell", "{}")
            }
            val appended = listOf(ChatMessage(Role.ASSISTANT, toolCalls = calls)) +
                calls.map {
                    ChatMessage(Role.TOOL, "ok " + it.id, toolCallId = it.id, toolName = "shell")
                }
            val out = ContextHygiene.shrinkToolResults(history + appended)
            // Byte-identity of the whole sent prefix across the append.
            assertEquals(history.map { it.text }, out.dropLast(appended.size).map { it.text })
            assertEquals(present.map { it.text },
                out.filter { it.toolCallId in present.map { p -> p.toolCallId } }
                    .map { it.text })
            history = history + appended
        }
        // The fold still batches on the cold prefix: marker-inclusive
        // quota truncates the oldest present dump, marker bytes and
        // the remaining present dumps untouched.
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                policyEvictionAllowed = true, compactionFoldAvailable = true))
        val foldedPresent = folded.filter {
            it.toolCallId in present.map { p -> p.toolCallId }
        }
        assertTrue(foldedPresent.first().text.contains("[truncated"))
        assertEquals(present.drop(1).map { it.text },
            foldedPresent.drop(1).map { it.text })
        assertEquals((1..29).map { truncatedDump(it).text },
            folded.filter { it.toolCallId in (1..29).map { i -> "c" + i } }
                .map { it.text })
    }

    @Test
    fun `present excess past the hard ceiling still batches warm once`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-" + i, toolCallId = "n" + i, toolName = "grep")
        }
        // Thirty present dumps: about 480k present excess, past the
        // 360k legacy hard ceiling with no marker excess at all.
        // The warm batch truncates the oldest twenty-five, leaving
        // about 80k present excess inside the high water mark.
        val history = (1..30).map { dump(it) } + recent
        val forced = ContextHygiene.shrinkToolResults(history)
        assertEquals(25, forced.count { it.text.contains("[truncated") })
        assertEquals(history.subList(25, 30).map { it.text },
            forced.subList(25, 30).map { it.text })
        // Idempotent: the marker excess the batch just created does
        // not reopen the gate on the next warm pass or append.
        val again = ContextHygiene.shrinkToolResults(
            forced + ChatMessage(Role.USER, "next"))
        assertEquals(forced.map { it.text }, again.dropLast(1).map { it.text })
    }

    @Test
    fun `current turn results and tool_search schemas are never shrunk`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        // Eight dumps after the latest user message are current-turn
        // work the model is still acting on: eligible only next turn.
        val currentTurn = listOf(ChatMessage(Role.USER, "do the thing")) +
            (1..8).map { dump(it) } + recent
        val out = ContextHygiene.shrinkToolResults(currentTurn)
        assertEquals(0, out.count { it.text.contains("truncated") })
        // Next turn the same dumps are stale, but a warm boundary
        // still rewrites nothing. The fold batches them.
        val nextTurn = ContextHygiene.shrinkToolResults(
            currentTurn + ChatMessage(Role.ASSISTANT, "done") +
                ChatMessage(Role.USER, "next thing"))
        assertEquals(0, nextTurn.count { it.text.contains("truncated") })
        val folded = ContextHygiene.shrinkToolResults(nextTurn,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(5, folded.count { it.text.contains("truncated") })
        // A tool_search result carries loaded schemas; truncating it
        // would cut the definition the model calls from.
        val schemaResult = ChatMessage(role = Role.TOOL,
            text = "Loaded tools: git_log\n" + "s".repeat(200_000),
            toolCallId = "ts1", toolName = "tool_search")
        val withSchema = listOf(schemaResult) + (1..8).map { dump(it) } + recent
        val shrunk = ContextHygiene.shrinkToolResults(withSchema,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))
        assertEquals(schemaResult.text, shrunk.first().text)
    }

    @Test
    fun `newest tool batch is never shrunk however large`() {
        val calls = (1..10).map { com.androidharness.app.core.ToolCallData("b$it", "shell", "{}") }
        val batch = calls.map {
            ChatMessage(role = Role.TOOL, text = "batch-" + "y".repeat(200_000),
                toolCallId = it.id, toolName = "shell")
        }
        val history = (1..8).map { dump(it) } +
            ChatMessage(role = Role.ASSISTANT, toolCalls = calls) + batch
        val out = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))
        // On a fold older stale dumps batch-truncate; every newest
        // batch result is verbatim.
        assertTrue(out.take(8).any { it.text.contains("truncated") })
        assertEquals(batch.map { it.text }, out.takeLast(10).map { it.text })
    }

    @Test
    fun `non-tool messages are never touched`() {
        val big = ChatMessage(role = Role.ASSISTANT, text = "a".repeat(50_000))
        val out = ContextHygiene.shrinkToolResults(listOf(big))
        assertEquals(big.text, out[0].text)
    }

    @Test
    fun `compaction summary is a system message not a user message`() {
        val msg = ContextHygiene.summaryMessage("goal was X")
        assertEquals(Role.SYSTEM, msg.role)
        assertTrue(msg.text.contains("goal was X"))
        assertTrue(msg.text.contains(AgentEngine.COMPACTION_PREFIX))
        assertFalse(msg.text.startsWith("goal was X"))
    }

    @Test
    fun `adjacent duplicate compaction notices collapse to one line`() {
        val notice = ContextHygiene.compactionNotice().text
        assertTrue(ContextHygiene.isDuplicateCompactionNotice(notice, notice))
        assertFalse(ContextHygiene.isDuplicateCompactionNotice(null, notice))
        assertFalse(ContextHygiene.isDuplicateCompactionNotice("a real message", notice))
        assertFalse(ContextHygiene.isDuplicateCompactionNotice(notice, "a real message"))
    }

    @Test
    fun `forModel starts at the last compaction summary`() {
        val history = listOf(
            ChatMessage(role = Role.USER, text = "old goal"),
            ChatMessage(role = Role.TOOL, text = "y".repeat(20_000), toolCallId = "old", toolName = "shell"),
            ContextHygiene.summaryMessage("kept goal"),
            ChatMessage(role = Role.USER, text = "continue"),
            ChatMessage(role = Role.TOOL, text = "fresh", toolCallId = "n1", toolName = "grep"),
        )
        val out = ContextHygiene.forModel(history)
        assertEquals(Role.SYSTEM, out.first().role)
        assertTrue(out.first().text.contains("kept goal"))
        assertTrue(out.none { it.text == "old goal" })
        assertEquals("continue", out[1].text)
        assertEquals("fresh", out[2].text)
    }

    @Test
    fun `forModel stale truncation is fold only at any window`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val history = (1..8).map { dump(it) } + recent +
            ChatMessage(role = Role.USER, text = "next thing")
        // Unknown or known window, a warm slice rewrites nothing
        // below the hard ceiling. A fold uses the legacy mark here.
        assertEquals(0, ContextHygiene.forModel(history).count { it.text.contains("truncated") })
        assertEquals(0, ContextHygiene.forModel(history, contextTokens = 0)
            .count { it.text.contains("truncated") })
        assertEquals(5, ContextHygiene.forModel(history,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true)).count { it.text.contains("truncated") })
        // A known 1M window scales the fold mark to 600k.
        val scaled = ContextHygiene.forModel(history, contextTokens = 1_000_000)
        assertEquals(0, scaled.count { it.text.contains("truncated") })
        assertEquals(history.map { it.text }, scaled.map { it.text })
    }

    @Test
    fun `forModel threads fold only hygiene for truncation and images`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val dumps = (1..8).map { dump(it) } + recent +
            ChatMessage(role = Role.USER, text = "next thing")
        // Mid-turn and boundary passes rewrite nothing below the
        // hard ceiling; only a compaction fold batches once.
        val deferred = ContextHygiene.forModel(dumps, deferToolTruncation = true)
        assertEquals(0, deferred.count { it.text.contains("truncated") })
        assertEquals(0, ContextHygiene.forModel(deferred).count { it.text.contains("truncated") })
        assertEquals(5, ContextHygiene.forModel(deferred,
            imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true)).count { it.text.contains("truncated") })
        // Images never evict on schedule through forModel: soft
        // pressure defers mid-turn and at the turn boundary, and
        // batches only when the caller allows policy eviction on a
        // compaction fold.
        val images = (1..40).map { imgTool(it, base64Chars = 300_000) } +
            ChatMessage(role = Role.USER, text = "next thing")
        val soft = ContextHygiene.ImagePressure(softMaxImageChars = 4_000_000)
        assertEquals(40, ContextHygiene.forModel(images, deferImageEviction = true,
            imagePressure = soft).sumOf { it.imageData.size })
        assertEquals(40, ContextHygiene.forModel(images, imagePressure = soft)
            .sumOf { it.imageData.size })
        assertTrue(ContextHygiene.forModel(images,
            imagePressure = soft.copy(policyEvictionAllowed = true,
                compactionFoldAvailable = true))
            .sumOf { it.imageData.size } < 40)
        assertEquals(40, ContextHygiene.forModel(images).sumOf { it.imageData.size })
    }

    private fun imgTool(i: Int, base64Chars: Int = 8) = ChatMessage(
        role = Role.TOOL, text = "result $i", toolCallId = "c$i",
        toolName = "read_image",
        imageData = listOf(ImageData("image/png", "b".repeat(base64Chars))),
        images = listOf(ImageRef("img-$i.png", "image/png")),
    )

    @Test
    fun `no pressure keeps every older image indefinitely`() {
        // Device shape that used to batch at the turn boundary and
        // re-bill about 188k suffix tokens: 42 screenshots, no
        // provider cap crossed, no heap signal. Nothing evicts, at
        // the boundary or mid-turn, however many rounds append.
        var history = (1..42).map { imgTool(it, base64Chars = 300_000) }
        assertEquals(42, ContextHygiene.shrinkToolResults(history)
            .sumOf { it.imageData.size })
        for (round in 43..60) {
            history = history + imgTool(round, base64Chars = 300_000)
            assertEquals(round, ContextHygiene.shrinkToolResults(history,
                deferImageEviction = round % 2 == 0).sumOf { it.imageData.size })
        }
    }

    @Test
    fun `hard provider cap evicts oldest once even mid-turn`() {
        // Meta-shaped cap: 50 images per request. 60 older images
        // batch down to half the cap (25) oldest first, deferred or
        // not, so screenshot bursts do not evict every turn or two;
        // the boundary is stable on append and on DB reload.
        val pressure = ContextHygiene.ImagePressure(hardMaxImages = 50)
        val history = (1..60).map { imgTool(it) }
        val out = ContextHygiene.shrinkToolResults(history,
            deferImageEviction = true, imagePressure = pressure)
        assertEquals(25, out.sumOf { it.imageData.size })
        assertEquals(List(35) { 0 } + List(25) { 1 }, out.map { it.imageData.size })
        val appended = history + imgTool(61)
        val fromWorking = ContextHygiene.shrinkToolResults(out + imgTool(61),
            imagePressure = pressure)
        // Stamped images are not present pressure: one append after
        // the batch uses headroom instead of sliding the boundary.
        assertEquals(26, fromWorking.sumOf { it.imageData.size })
        assertEquals(out.map { it.text to it.imageData.size },
            fromWorking.dropLast(1).map { it.text to it.imageData.size })
        // A DB reload with the persisted boundary replays the same
        // working copy. Without replay it re-derives from 61 present.
        val fromReload = ContextHygiene.shrinkToolResults(appended,
            replayEvictedKeys = ContextHygiene.evictedImageKeys(out),
            imagePressure = pressure.copy(restartReplay = true))
        assertEquals(fromReload.map { it.text to it.imageData.size },
            fromWorking.map { it.text to it.imageData.size })
        assertEquals(26, fromReload.sumOf { it.imageData.size })
    }

    @Test
    fun `rejection eviction reaches exempt images only when asked`() {
        // One newest photo message over the cap: proactive hygiene
        // keeps every photo (frozen exemption) and the provider
        // rejects; the rejection backstop must evict the oldest
        // half of that same message or its retry is identical and
        // the turn falls through to stripping every image.
        val photos = (1..60).map { ImageData("image/png", "p$it") }
        val refs = (1..60).map { ImageRef("p$it.png", "image/png") }
        val history = listOf(ChatMessage(Role.USER, "describe these",
            imageData = photos, images = refs))
        val proactive = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(hardMaxImages = 50))
        assertEquals(60, proactive.single().imageData.size)
        val backstop = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                hardMaxImages = 50, evictExemptImages = true)).single()
        assertEquals(25, backstop.imageData.size)
        // Newest survive; evicted refs are stamped, text untouched.
        assertEquals(photos.takeLast(25), backstop.imageData)
        assertEquals(35, backstop.images.count { it.evictedBase64Chars != null })
        assertEquals("describe these", backstop.text)
        // Idempotent: the same pressure on the shrunk copy is a no-op.
        assertEquals(backstop, ContextHygiene.shrinkToolResults(
            listOf(backstop),
            imagePressure = ContextHygiene.ImagePressure(
                hardMaxImages = 50, evictExemptImages = true)).single())
    }

    @Test
    fun `rejection eviction keeps kept envelopes byte frozen`() {
        // Fresh tool batch over the cap: evicted envelopes flip to
        // omitted, kept envelopes stay byte-identical (envelope
        // freeze), so the only rewritten bytes are the state
        // changes themselves.
        val calls = (1..60).map {
            com.androidharness.app.core.ToolCallData("image-$it", "view_chat_image", "{}")
        }
        val history = listOf(ChatMessage(Role.ASSISTANT, toolCalls = calls)) +
            calls.map {
                ChatMessage(Role.TOOL,
                    "{\"ok\":true,\"image_attached\":true,\"image_id\":\"${it.id}\"}",
                    toolCallId = it.id, toolName = it.name,
                    imageData = listOf(ImageData("image/png", it.id)),
                    images = listOf(ImageRef("${it.id}.png", "image/png")))
            }
        val out = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                hardMaxImages = 50, evictExemptImages = true))
        assertEquals(25, out.sumOf { it.imageData.size })
        assertEquals(history.drop(36).map { it.text }, out.drop(36).map { it.text })
        assertTrue(out.drop(1).take(35).all {
            it.imageData.isEmpty() && it.text.contains("\"image_attached\":false")
        })
    }

    @Test
    fun `hard byte cap and relief evict oldest deterministically`() {
        val history = (1..16).map { imgTool(it, base64Chars = 300_000) }
        // 4.8M chars against a 2M hard cap: batch to half,
        // evict oldest thirteen, 0.9M left.
        val capped = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(hardMaxImageChars = 2_000_000))
        assertEquals(List(13) { 0 } + List(3) { 1 }, capped.map { it.imageData.size })
        // Context relief drops exactly the requested oldest count.
        val relieved = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(relieveImages = 5))
        assertEquals(List(5) { 0 } + List(11) { 1 }, relieved.map { it.imageData.size })
        // Explicit zero budget still evicts the older pool at once.
        assertEquals(0, ContextHygiene.shrinkToolResults(history, maxImages = 0,
            deferImageEviction = true).sumOf { it.imageData.size })
    }

    @Test
    fun `soft heap cap defers at turn boundary and batches only on fold`() {
        val history = (1..42).map { imgTool(it, base64Chars = 300_000) }
        val soft = ContextHygiene.ImagePressure(
            softMaxImageChars = ImagePressurePolicy.SOFT_MAX_IMAGE_CHARS)
        // 12.6M chars is under the 32M soft bound: nothing evicts.
        assertEquals(42, ContextHygiene.shrinkToolResults(history,
            imagePressure = soft).sumOf { it.imageData.size })
        val tight = ContextHygiene.ImagePressure(softMaxImageChars = 4_000_000)
        assertEquals(42, ContextHygiene.shrinkToolResults(history,
            deferImageEviction = true, imagePressure = tight)
            .sumOf { it.imageData.size })
        val boundary = ContextHygiene.shrinkToolResults(history,
            imagePressure = tight)
        assertEquals(42, boundary.sumOf { it.imageData.size })
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = tight.copy(policyEvictionAllowed = true,
                compactionFoldAvailable = true))
        assertEquals(6, folded.sumOf { it.imageData.size })
        assertEquals(1, folded.last().imageData.size)
    }

    @Test
    fun `evicted images stop costing the estimate allowance`() {
        val history = (1..10).map { imgTool(it) }
        val out = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(hardMaxImages = 4))
        // Crossing the cap batches down to half (2), and only those
        // surviving images cost the allowance: the eight evicted
        // stamped refs cost nothing.
        assertEquals(2, out.sumOf { it.imageData.size })
        assertEquals(out.sumOf { it.imageData.size },
            out.sumOf { ContextEstimator.presentImages(it) })
        // Unresolved DB history still counts its unstamped refs.
        val unresolved = history.map { it.copy(imageData = emptyList()) }
        assertEquals(10, unresolved.sumOf { ContextEstimator.presentImages(it) })
    }

    @Test
    fun `provider pressure caps match documented counts and AH2 char policy`() {
        fun cfg(type: com.androidharness.app.llm.ProviderType, url: String) =
            com.androidharness.app.llm.ProviderConfig("id", "n", type, url, "m")
        val meta = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
                "https://api.meta.ai/v1"), 1_000_000, heapPressure = false)
        assertEquals(50, meta.hardMaxImages)
        val anthropic200k = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.ANTHROPIC,
                "https://api.anthropic.com"), 200_000, heapPressure = false)
        assertEquals(100, anthropic200k.hardMaxImages)
        val anthropic1m = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.ANTHROPIC,
                "https://api.anthropic.com"), 1_000_000, heapPressure = false)
        assertEquals(600, anthropic1m.hardMaxImages)
        val anthropicUnknown = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.ANTHROPIC,
                "https://api.anthropic.com"), 0, heapPressure = false)
        assertEquals(100, anthropicUnknown.hardMaxImages)
        assertEquals(96_000_000L, anthropicUnknown.hardMaxImageChars)
        assertEquals(24_000_000L, anthropicUnknown.policyMaxImageChars)
        val openai = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.OPENAI_RESPONSES,
                "https://api.openai.com/v1"), 1_000_000, heapPressure = false)
        assertEquals(1_500, openai.hardMaxImages)
        val gemini = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.GEMINI,
                "https://generativelanguage.googleapis.com/v1beta"),
            1_000_000, heapPressure = false)
        assertEquals(3_000, gemini.hardMaxImages)
        assertEquals(64_000_000L, gemini.hardMaxImageChars)
        assertEquals(16_000_000L, gemini.policyMaxImageChars)
        // Azure documented count is 50 (GPT-4o/GPT-4.1); the 16M
        // char cap is AH2 policy, not a vendor limit.
        val azure = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
                "https://example.openai.azure.com"), 1_000_000,
            heapPressure = false)
        assertEquals(50, azure.hardMaxImages)
        assertEquals(64_000_000L, azure.hardMaxImageChars)
        assertEquals(16_000_000L, azure.policyMaxImageChars)
        val heap = ImagePressurePolicy.forRun(
            cfg(com.androidharness.app.llm.ProviderType.OPENAI_COMPAT,
                "https://api.meta.ai/v1"), 1_000_000, heapPressure = true)
        // Heap signal is its own fold-only ceiling; hard request
        // bytes and AH2 policy bytes stay separate.
        assertEquals(ImagePressurePolicy.HEAP_MAX_IMAGE_CHARS, heap.heapMaxImageChars)
        assertEquals(96_000_000L, heap.hardMaxImageChars)
        assertEquals(24_000_000L, heap.policyMaxImageChars)
    }

    @Test
    fun `restart replay keeps the persisted boundary and skips soft and heap caps`() {
        // Last sent request evicted under a fold heap batch to half
        // the 6M cap: ten present images, 3M chars.
        val history = (1..30).map { imgTool(it, base64Chars = 300_000) }
        val sent = ContextHygiene.shrinkToolResults(history,
            imagePressure = ContextHygiene.ImagePressure(
                heapMaxImageChars = 6_000_000,
                policyEvictionAllowed = true,
                compactionFoldAvailable = true))
        assertEquals(10, sent.sumOf { it.imageData.size })
        val keys = ContextHygiene.evictedImageKeys(sent)
        assertEquals(20, keys.size)
        // Restart: DB reload resolves every image again and cold-start
        // trim trips the heap signal, plus three appends. Replay must
        // reproduce the sent boundary exactly, no deeper batch, no
        // resurrection, even though soft and heap caps are crossed.
        val reloaded = history + (31..33).map { imgTool(it, base64Chars = 300_000) }
        val replayed = ContextHygiene.shrinkToolResults(reloaded,
            replayEvictedKeys = keys,
            imagePressure = ContextHygiene.ImagePressure(
                softMaxImageChars = 4_000_000,
                heapMaxImageChars = 6_000_000,
                restartReplay = true))
        assertEquals(sent.map { it.text to it.imageData.size },
            replayed.dropLast(3).map { it.text to it.imageData.size })
        assertEquals(13, replayed.sumOf { it.imageData.size })
        // Without replay, policy caps now defer at the boundary, so
        // evicted images would resurrect and rewrite early history.
        val rederived = ContextHygiene.shrinkToolResults(reloaded,
            imagePressure = ContextHygiene.ImagePressure(
                heapMaxImageChars = 6_000_000))
        assertEquals(33, rederived.sumOf { it.imageData.size })
        // Next boundary request: policy caps still defer, and stamped
        // chars do not count, so no deeper slide.
        val next = ContextHygiene.shrinkToolResults(replayed,
            imagePressure = ContextHygiene.ImagePressure(
                heapMaxImageChars = 6_000_000))
        assertEquals(13, next.sumOf { it.imageData.size })
        assertEquals(replayed.map { it.text to it.imageData.size },
            next.map { it.text to it.imageData.size })
    }

    @Test
    fun `restart replay still enforces the hard provider cap`() {
        // Meta-shaped 50 cap: replay stamps ten, appends push present
        // images to 51, so replay batches once to half cap, 25, even
        // though soft and heap caps are skipped. Stamped images do
        // not count toward present pressure.
        val history = (1..61).map { imgTool(it) }
        val out = ContextHygiene.shrinkToolResults(history,
            replayEvictedKeys = ContextHygiene.evictedImageKeys(
                ContextHygiene.shrinkToolResults((1..50).map { imgTool(it) },
                    imagePressure = ContextHygiene.ImagePressure(
                        relieveImages = 10))),
            imagePressure = ContextHygiene.ImagePressure(
                hardMaxImages = 50, restartReplay = true))
        assertEquals(25, out.sumOf { it.imageData.size })
        assertEquals(List(36) { 0 } + List(25) { 1 }, out.map { it.imageData.size })
    }

    @Test
    fun `tool text beyond the storage cap is clamped to the DB form`() {
        val huge = ChatMessage(role = Role.TOOL, text = "z".repeat(300_000),
            toolCallId = "big", toolName = "shell")
        val out = ContextHygiene.shrinkToolResults(listOf(huge)).single()
        assertEquals(com.androidharness.app.data.clampForStorage(huge.text), out.text)
        // Reloading the DB form and shrinking again changes nothing.
        assertEquals(out.text, ContextHygiene.shrinkToolResults(listOf(out)).single().text)
    }

    @Test
    fun `diagnostics labels are unchanged`() {
        val history = (1..(ContextHygiene.RECENT_FULL_TOOLS + 8)).map { dump(it) }
        assertEquals("shrink",
            CachePrefixLogger.hygieneChangeLabel(history, ContextHygiene.shrinkToolResults(history,
                imagePressure = ContextHygiene.ImagePressure(policyEvictionAllowed = true, compactionFoldAvailable = true))))
        val images = (1..60).map { imgTool(it) }
        assertEquals("imageEvicted",
            CachePrefixLogger.hygieneChangeLabel(images, ContextHygiene.shrinkToolResults(images,
                imagePressure = ContextHygiene.ImagePressure(hardMaxImages = 50))))
        val both = history + images
        assertEquals("shrink+imageEvicted",
            CachePrefixLogger.hygieneChangeLabel(both,
                ContextHygiene.shrinkToolResults(both,
                    imagePressure = ContextHygiene.ImagePressure(hardMaxImages = 50,
                        policyEvictionAllowed = true, compactionFoldAvailable = true))))
        val calm = (1..3).map { dump(it, chars = 100) }
        assertEquals(null,
            CachePrefixLogger.hygieneChangeLabel(calm, ContextHygiene.shrinkToolResults(calm)))
    }

    @Test
    fun `policy caps defer at turn start while provider count cap batches to half`() {
        // Device shape: under Meta's 50-image count cap and hard byte
        // ceiling, but over AH2 policy and heap caps. Request 1 must
        // keep every image; only a compaction fold may batch policy
        // pressure, to half the tightest cap.
        val history = (1..42).map { imgTool(it, base64Chars = 600_000) }
        val pressure = ContextHygiene.ImagePressure(
            hardMaxImages = 50,
            hardMaxImageChars = 96_000_000,
            policyMaxImageChars = 24_000_000,
            heapMaxImageChars = 16_000_000,
            softMaxImageChars = 32_000_000,
        )
        val (boundary, report) = ContextHygiene.shrinkToolResultsWithReport(
            history, imagePressure = pressure)
        assertEquals(42, boundary.sumOf { it.imageData.size })
        assertEquals(history.map { it.text }, boundary.map { it.text })
        assertEquals(null, report.trigger)
        assertEquals(listOf("policy", "heap"), report.deferredTriggers)
        assertEquals(42, report.presentCountBefore)
        assertEquals(25_200_000L, report.presentCharsBefore)
        val folded = ContextHygiene.shrinkToolResults(history,
            imagePressure = pressure.copy(policyEvictionAllowed = true,
                compactionFoldAvailable = true))
        assertEquals(13, folded.sumOf { it.imageData.size })
        assertEquals(List(29) { 0 } + List(13) { 1 },
            folded.map { it.imageData.size })
        // Crossing the actual provider count cap still batches
        // mid-turn, once, down to half of 50.
        val overCount = (1..51).map { imgTool(it, base64Chars = 600_000) }
        val (capped, cappedReport) =
            ContextHygiene.shrinkToolResultsWithReport(overCount,
                deferImageEviction = true, imagePressure = pressure)
        assertEquals(25, capped.sumOf { it.imageData.size })
        assertEquals("count", cappedReport.trigger)
        assertEquals(50L, cappedReport.capValue)
        assertEquals(51, cappedReport.presentCountBefore)
        assertEquals(25, cappedReport.presentCountAfter)
        assertEquals(26, cappedReport.evictedCount)
        assertEquals(0, cappedReport.boundaryIndex)
        assertEquals(
            "imageEvict(count,50,51,25,30600000,15000000,26,0,0)",
            cappedReport.labelComponent())
        assertEquals(1, capped.last().imageData.size)
    }

    @Test
    fun `consecutive screenshot turns do not evict on every request one`() {
        // Device pattern: boundary advanced msg[112] to msg[118] on
        // consecutive turns. Policy caps crossed the whole time, but
        // they are fold-only now. Hard count batches once to half,
        // then several screenshot turns append with no eviction.
        val pressure = ContextHygiene.ImagePressure(
            hardMaxImages = 50,
            hardMaxImageChars = 96_000_000,
            policyMaxImageChars = 24_000_000,
            heapMaxImageChars = 16_000_000,
            softMaxImageChars = 32_000_000,
        )
        var working = (1..42).map { imgTool(it, base64Chars = 600_000) }
        var next = 43
        repeat(2) {
            val (out, report) = ContextHygiene.shrinkToolResultsWithReport(
                working, imagePressure = pressure)
            assertEquals(null, report.trigger)
            assertEquals(working.sumOf { it.imageData.size },
                out.sumOf { it.imageData.size })
            working = out + (next until next + 3).map {
                imgTool(it, base64Chars = 600_000)
            }
            next += 3
        }
        // Present count is now 48. One more screenshot turn crosses
        // the provider cap and batches once to 25.
        working += (next until next + 3).map {
            imgTool(it, base64Chars = 600_000)
        }
        next += 3
        val (batched, batchReport) =
            ContextHygiene.shrinkToolResultsWithReport(
                working, imagePressure = pressure)
        assertEquals("count", batchReport.trigger)
        assertEquals(25, batched.sumOf { it.imageData.size })
        working = batched
        // Restart replay from a fully resolved DB copy reproduces the
        // same boundary, and following screenshot turns do not evict.
        val resolved = (1 until next).map {
            imgTool(it, base64Chars = 600_000)
        }
        working = ContextHygiene.shrinkToolResults(resolved,
            replayEvictedKeys = ContextHygiene.evictedImageKeys(working),
            imagePressure = pressure.copy(restartReplay = true))
        assertEquals(25, working.sumOf { it.imageData.size })
        repeat(4) {
            val (out, report) = ContextHygiene.shrinkToolResultsWithReport(
                working, imagePressure = pressure)
            assertEquals(null, report.trigger)
            assertEquals(working.map { it.text to it.imageData.size },
                out.map { it.text to it.imageData.size })
            working = out + (next until next + 3).map {
                imgTool(it, base64Chars = 600_000)
            }
            next += 3
        }
        assertEquals(37, working.sumOf { it.imageData.size })
    }

    @Test
    fun `count batch headroom is real across appends`() {
        val pressure = ContextHygiene.ImagePressure(hardMaxImages = 50)
        var working = ContextHygiene.shrinkToolResults(
            (1..51).map { imgTool(it) },
            deferImageEviction = true, imagePressure = pressure)
        assertEquals(25, working.sumOf { it.imageData.size })
        assertEquals(List(26) { 0 } + List(25) { 1 },
            working.map { it.imageData.size })
        for (next in 52..76) {
            val before = working.map { it.text to it.imageData.size }
            working = ContextHygiene.shrinkToolResults(
                working + imgTool(next),
                deferImageEviction = true, imagePressure = pressure)
            assertEquals(before, working.dropLast(1)
                .map { it.text to it.imageData.size })
        }
        assertEquals(50, working.sumOf { it.imageData.size })
        val batched = ContextHygiene.shrinkToolResults(
            working + imgTool(77),
            deferImageEviction = true, imagePressure = pressure)
        assertEquals(25, batched.sumOf { it.imageData.size })
        assertEquals(List(52) { 0 } + List(25) { 1 },
            batched.map { it.imageData.size })
    }

    @Test
    fun `byte batch headroom and relief count present images only`() {
        val pressure = ContextHygiene.ImagePressure(
            hardMaxImageChars = 2_000_000)
        var working = ContextHygiene.shrinkToolResults(
            (1..16).map { imgTool(it, base64Chars = 300_000) },
            imagePressure = pressure)
        assertEquals(3, working.sumOf { it.imageData.size })
        // Appends use the low-watermark headroom first. Present chars
        // cross 2M only on the fourth append, then batch once to 1M.
        for (next in 17..19) {
            working = ContextHygiene.shrinkToolResults(
                working + imgTool(next, base64Chars = 300_000),
                imagePressure = pressure)
        }
        assertEquals(6, working.sumOf { it.imageData.size })
        working = ContextHygiene.shrinkToolResults(
            working + imgTool(20, base64Chars = 300_000),
            imagePressure = pressure)
        assertEquals(3, working.sumOf { it.imageData.size })
        // Relief is additional present evictions, not a total that
        // already-stamped images can satisfy.
        val relieved = ContextHygiene.shrinkToolResults(working,
            imagePressure = ContextHygiene.ImagePressure(relieveImages = 2))
        assertEquals(1, relieved.sumOf { it.imageData.size })
    }

    @Test
    fun `stamped identity does not swap onto an earlier image`() {
        val earlyPhoto = ChatMessage(
            role = Role.USER, text = "early photo",
            imageData = listOf(ImageData("image/png", "aaaaaaaa")),
            images = listOf(ImageRef("early.png", "image/png")),
        )
        val stampedTools = ContextHygiene.shrinkToolResults(
            (1..4).map { imgTool(it) },
            imagePressure = ContextHygiene.ImagePressure(relieveImages = 2))
        val newerPhoto = earlyPhoto.copy(
            text = "newer photo",
            images = listOf(ImageRef("newer.png", "image/png")),
        )
        val out = ContextHygiene.shrinkToolResults(
            listOf(earlyPhoto) + stampedTools + newerPhoto)
        assertEquals(1, out.first().imageData.size)
        assertEquals(listOf(0, 0, 1, 1),
            out.drop(1).dropLast(1).map { it.imageData.size })
        assertEquals(ContextHygiene.evictedImageKeys(stampedTools),
            ContextHygiene.evictedImageKeys(out.drop(1).dropLast(1)))
    }

    @Test
    fun `fold eviction replays on next turn DB reload in-process`() {
        // Policy eviction runs on the folded tail only. Next turn
        // history reloads from the DB with every image resolved and
        // policy eviction is not allowed, so without replay the
        // evicted images resurrect and rewrite the suffix.
        val dbHistory = (1..6).map { imgTool(it, base64Chars = 600_000) } +
            ChatMessage(Role.USER, "next")
        val folded = ContextHygiene.shrinkToolResults(dbHistory,
            imagePressure = ContextHygiene.ImagePressure(
                policyMaxImageChars = 2_000_000,
                policyEvictionAllowed = true,
                compactionFoldAvailable = true))
        val evicted = ContextHygiene.evictedImageKeys(folded)
        assertTrue(evicted.isNotEmpty())
        // No replay: resurrection (the bug this guards).
        val resurrected = ContextHygiene.shrinkToolResults(dbHistory,
            imagePressure = ContextHygiene.ImagePressure(
                policyMaxImageChars = 2_000_000))
        assertEquals(6, resurrected.sumOf { it.imageData.size })
        // Replay: byte-identical boundary, no new eviction batch.
        val (replayed, report) = ContextHygiene.shrinkToolResultsWithReport(
            dbHistory,
            replayEvictedKeys = evicted,
            imagePressure = ContextHygiene.ImagePressure(
                policyMaxImageChars = 2_000_000))
        assertEquals(folded.map { it.text to it.imageData.size },
            replayed.map { it.text to it.imageData.size })
        assertEquals(evicted, ContextHygiene.evictedImageKeys(replayed))
        assertEquals("replay", report.trigger)
    }

    @Test
    fun `exempt message keeps stamp while bytes are missing`() {
        // Rejection-path eviction can stamp the newest photo
        // message; replaying it next turn must keep the stamp or
        // the snapshot drops the key and the image resurrects the
        // turn after.
        val photo = ChatMessage(
            role = Role.USER, text = "photo",
            imageData = listOf(ImageData("image/png", "aaaaaaaa")),
            images = listOf(ImageRef("p.png", "image/png")),
        )
        val keys = ContextHygiene.evictedImageKeys(listOf(
            photo.copy(imageData = emptyList(),
                images = listOf(ImageRef("p.png", "image/png",
                    evictedBase64Chars = 8)))))
        val out = ContextHygiene.shrinkToolResults(listOf(photo),
            replayEvictedKeys = keys)
        assertEquals(0, out.single().imageData.size)
        assertEquals(keys, ContextHygiene.evictedImageKeys(out))
    }
}
