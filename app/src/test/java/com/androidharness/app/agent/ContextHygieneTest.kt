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
    fun `no shrink below the high water mark, one batch down toward low water above it`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        // Seven stale dumps of about 16k excess each stay under the
        // 120k high water mark: nothing is rewritten at all.
        val below = ContextHygiene.shrinkToolResults((1..7).map { dump(it) } + recent)
        assertEquals(0, below.count { it.text.contains("truncated") })
        // The eighth crosses it: one batch truncates the oldest five,
        // leaving about 48k stale excess, near the 40k low water mark,
        // instead of truncating one result per round from here on.
        val above = ContextHygiene.shrinkToolResults((1..8).map { dump(it) } + recent)
        assertEquals(5, above.count { it.text.contains("truncated") })
        assertTrue(above[0].text.contains("read_tool_output"))
        assertTrue(above[0].text.contains("tool_call_id=\"c1\""))
        assertTrue(above[0].text.startsWith("dump-1-"))
        assertEquals("keep-1", above[8].text)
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
    fun `mid-turn truncation defers to the boundary below the hard ceiling`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        // Crosses the legacy high water mark, far below 3x it: a
        // deferred mid-turn pass rewrites nothing, the boundary pass
        // runs the batch once.
        val history = (1..8).map { dump(it) } + recent
        val midTurn = ContextHygiene.shrinkToolResults(history, deferToolTruncation = true)
        assertEquals(0, midTurn.count { it.text.contains("truncated") })
        val boundary = ContextHygiene.shrinkToolResults(midTurn)
        assertEquals(5, boundary.count { it.text.contains("truncated") })
        // Past the hard ceiling the batch runs even mid-turn, so one
        // very long turn stays bounded.
        val huge = (1..30).map { dump(it) } + recent
        val forced = ContextHygiene.shrinkToolResults(huge, deferToolTruncation = true)
        assertTrue(forced.count { it.text.contains("truncated") } > 0)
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
        // Next turn the same dumps are stale and batch at the boundary.
        val nextTurn = ContextHygiene.shrinkToolResults(
            currentTurn + ChatMessage(Role.ASSISTANT, "done") +
                ChatMessage(Role.USER, "next thing"))
        assertEquals(5, nextTurn.count { it.text.contains("truncated") })
        // A tool_search result carries loaded schemas; truncating it
        // would cut the definition the model calls from.
        val schemaResult = ChatMessage(role = Role.TOOL,
            text = "Loaded tools: git_log\n" + "s".repeat(200_000),
            toolCallId = "ts1", toolName = "tool_search")
        val withSchema = listOf(schemaResult) + (1..8).map { dump(it) } + recent
        val shrunk = ContextHygiene.shrinkToolResults(withSchema)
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
        val out = ContextHygiene.shrinkToolResults(history)
        // Older stale dumps batch-truncate; every batch result is verbatim.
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
    fun `forModel scales stale thresholds with the context window and defaults to legacy`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val history = (1..8).map { dump(it) } + recent +
            ChatMessage(role = Role.USER, text = "next thing")
        // Unknown window (the default) keeps the legacy 120k mark.
        assertEquals(5, ContextHygiene.forModel(history).count { it.text.contains("truncated") })
        assertEquals(5, ContextHygiene.forModel(history, contextTokens = 0)
            .count { it.text.contains("truncated") })
        // A known 1M window scales the mark to 600k: nothing rewrites.
        val scaled = ContextHygiene.forModel(history, contextTokens = 1_000_000)
        assertEquals(0, scaled.count { it.text.contains("truncated") })
        assertEquals(history.map { it.text }, scaled.map { it.text })
    }

    @Test
    fun `forModel threads mid-turn deferral for truncation and image eviction`() {
        val recent = (1..ContextHygiene.RECENT_FULL_TOOLS).map { i ->
            ChatMessage(role = Role.TOOL, text = "keep-$i", toolCallId = "n$i", toolName = "grep")
        }
        val dumps = (1..8).map { dump(it) } + recent +
            ChatMessage(role = Role.USER, text = "next thing")
        // Deferred mid-turn pass rewrites nothing below the hard ceiling,
        // even at the legacy thresholds; the boundary pass batches once.
        val deferred = ContextHygiene.forModel(dumps, deferToolTruncation = true)
        assertEquals(0, deferred.count { it.text.contains("truncated") })
        assertEquals(5, ContextHygiene.forModel(deferred).count { it.text.contains("truncated") })
        // Image eviction defers the same way through forModel.
        val count = 2 + ContextHygiene.IMAGE_STEP
        val images = (1..count).map { imgTool(it) } +
            ChatMessage(role = Role.USER, text = "next thing")
        assertEquals(count, ContextHygiene.forModel(images, deferImageEviction = true)
            .sumOf { it.imageData.size })
        assertEquals(2, ContextHygiene.forModel(images).sumOf { it.imageData.size })
    }

    private fun imgTool(i: Int, base64Chars: Int = 8) = ChatMessage(
        role = Role.TOOL, text = "result $i", toolCallId = "c$i",
        toolName = "read_image",
        imageData = listOf(ImageData("image/png", "b".repeat(base64Chars))),
        images = listOf(ImageRef("img-$i.png", "image/png")),
    )

    @Test
    fun `evicts older images in one stepped batch beyond the quota`() {
        // Quota 2 plus one full IMAGE_STEP batch: the batch is evicted.
        val count = 2 + ContextHygiene.IMAGE_STEP
        val out = ContextHygiene.shrinkToolResults((1..count).map { imgTool(it) }, maxImages = 2)
        assertEquals(2, out.sumOf { it.imageData.size })
        assertEquals(1, out[count - 2].imageData.size)
        assertEquals(1, out[count - 1].imageData.size)
        assertEquals("result 1", out[0].text)
        // Below one full step beyond quota, nothing is evicted yet.
        val below = ContextHygiene.shrinkToolResults((1..6).map { imgTool(it) }, maxImages = 2)
        assertEquals(6, below.sumOf { it.imageData.size })
    }

    @Test
    fun `prefix bytes stable across rounds until the next high water crossing`() {
        // Eight stale dumps cross the high water mark and batch-truncate
        // five. Appending one result per round must not rewrite earlier
        // bytes until stale excess crosses the next span boundary.
        var history = (1..(ContextHygiene.RECENT_FULL_TOOLS + 8)).map { dump(it) }
        var previous = ContextHygiene.shrinkToolResults(history)
        assertEquals(5, previous.count { it.text.contains("truncated") })
        for (round in 1..4) {
            history = history + dump(history.size + 1)
            val out = ContextHygiene.shrinkToolResults(history)
            assertEquals(
                "round $round rewrote deep history",
                previous.map { it.text },
                out.dropLast(1).map { it.text },
            )
            previous = out
        }
        // Crossing the next boundary truncates the next batch at once.
        history = history + dump(history.size + 1)
        val crossed = ContextHygiene.shrinkToolResults(history)
        assertEquals(10, crossed.count { it.text.contains("truncated") })
    }

    @Test
    fun `shrunk working copy and DB reload derive the same boundary`() {
        val full = (1..(ContextHygiene.RECENT_FULL_TOOLS + 8)).map { dump(it) }
        val working = ContextHygiene.shrinkToolResults(full)
        // Two more rounds append to both copies; the working copy holds
        // truncated text, the reload holds full text, and the marker
        // lengths must make the boundaries agree byte for byte.
        val appended = listOf(dump(100), dump(101))
        val fromWorking = ContextHygiene.shrinkToolResults(working + appended)
        val fromReload = ContextHygiene.shrinkToolResults(full + appended)
        assertEquals(fromReload.map { it.text }, fromWorking.map { it.text })
    }

    @Test
    fun `image eviction is stepped and prefix stable between boundaries`() {
        val step = ContextHygiene.IMAGE_STEP
        var history = (1..(2 + step)).map { imgTool(it) }
        var previous = ContextHygiene.shrinkToolResults(history, maxImages = 2)
        assertEquals(2, previous.sumOf { it.imageData.size })
        history = history + imgTool(3 + step)
        val out = ContextHygiene.shrinkToolResults(history, maxImages = 2)
        assertEquals(previous.map { it.text to it.imageData }, out.dropLast(1).map { it.text to it.imageData })
        assertEquals(3, out.sumOf { it.imageData.size })
        for (i in 4 + step..2 + 2 * step) history = history + imgTool(i)
        val crossed = ContextHygiene.shrinkToolResults(history, maxImages = 2)
        assertEquals(2, crossed.sumOf { it.imageData.size })
    }

    @Test
    fun `evicted working copy and DB reload derive the same image boundary`() {
        val full = (1..(2 + ContextHygiene.IMAGE_STEP)).map { imgTool(it) }
        val working = ContextHygiene.shrinkToolResults(full, maxImages = 2)
        assertEquals(2, working.sumOf { it.imageData.size })
        val appended = listOf(imgTool(100), imgTool(101))
        val fromWorking = ContextHygiene.shrinkToolResults(working + appended, maxImages = 2)
        val fromReload = ContextHygiene.shrinkToolResults(full + appended, maxImages = 2)
        assertEquals(
            fromReload.map { it.text to it.imageData.size },
            fromWorking.map { it.text to it.imageData.size },
        )
    }

    @Test
    fun `older image bytes evict in one high low batch`() {
        // Sixteen older images of 300k base64 chars: 4.8M total passes
        // the 4M high water mark, so one batch evicts the oldest seven
        // (2.1M removed, remainder in the low-to-high span), even
        // though the count step alone would evict nothing yet.
        val history = (1..16).map { imgTool(it, base64Chars = 300_000) }
        val out = ContextHygiene.shrinkToolResults(history, maxImages = 2)
        assertEquals(9, out.sumOf { it.imageData.size })
        assertEquals(List(7) { 0 } + List(9) { 1 }, out.map { it.imageData.size })
        // A small append below the next crossing rewrites nothing.
        val appended = ContextHygiene.shrinkToolResults(history + imgTool(17, base64Chars = 1_000), maxImages = 2)
        assertEquals(out.map { it.imageData.size }, appended.dropLast(1).map { it.imageData.size })
        // The already-evicted working copy derives the same boundary.
        val fromWorking = ContextHygiene.shrinkToolResults(out + imgTool(17, base64Chars = 1_000), maxImages = 2)
        assertEquals(appended.map { it.imageData.size }, fromWorking.map { it.imageData.size })
    }

    @Test
    fun `mid-turn deferral keeps images until the turn boundary`() {
        // A full count batch is due, but a deferred mid-turn pass must
        // not rewrite early history; the boundary pass evicts it.
        val count = 2 + ContextHygiene.IMAGE_STEP
        val history = (1..count).map { imgTool(it) }
        val deferred = ContextHygiene.shrinkToolResults(history, maxImages = 2,
            deferImageEviction = true)
        assertEquals(count, deferred.sumOf { it.imageData.size })
        val boundary = ContextHygiene.shrinkToolResults(deferred, maxImages = 2)
        assertEquals(2, boundary.sumOf { it.imageData.size })
        // Byte batches defer the same way.
        val big = (1..16).map { imgTool(it, base64Chars = 300_000) }
        assertEquals(16, ContextHygiene.shrinkToolResults(big, maxImages = 2,
            deferImageEviction = true).sumOf { it.imageData.size })
        // An explicit zero budget still evicts immediately, deferred or not.
        assertEquals(0, ContextHygiene.shrinkToolResults(history, maxImages = 0,
            deferImageEviction = true).sumOf { it.imageData.size })
    }

    @Test
    fun `mid-turn deferral still evicts past the hard ceiling`() {
        // Four full count steps beyond quota: the deferred pass evicts
        // the quantized batch so a long turn stays bounded.
        val count = 2 + 4 * ContextHygiene.IMAGE_STEP
        val history = (1..count).map { imgTool(it) }
        val out = ContextHygiene.shrinkToolResults(history, maxImages = 2,
            deferImageEviction = true)
        assertEquals(2, out.sumOf { it.imageData.size })
        // Past the byte hard ceiling the batch also runs mid-turn.
        val big = (1..60).map { imgTool(it, base64Chars = 300_000) }
        val bigOut = ContextHygiene.shrinkToolResults(big, maxImages = 2,
            deferImageEviction = true)
        assertTrue(bigOut.sumOf { it.imageData.size } < 60)
        // Newest images are never the ones evicted.
        assertEquals(1, bigOut.last().imageData.size)
        assertEquals(1, bigOut[bigOut.size - 2].imageData.size)
    }

    @Test
    fun `image marks scale with context and screenshot batches defer mid-turn`() {
        // 1M window: 8M-char high mark, 4M low, 32M mid-turn ceiling.
        assertEquals(8_000_000L, ContextHygiene.imageHighWaterChars(1_000_000))
        assertEquals(4_000_000L, ContextHygiene.imageLowWaterChars(1_000_000))
        assertEquals(32_000_000L, ContextHygiene.imageHardWaterChars(1_000_000))
        // Unknown or small windows keep the legacy pair.
        assertEquals(ContextHygiene.IMAGE_HIGH_WATER_CHARS,
            ContextHygiene.imageHighWaterChars(0))
        assertEquals(ContextHygiene.IMAGE_HIGH_WATER_CHARS,
            ContextHygiene.imageHighWaterChars(128_000))
        // Device shape: 40 older screenshots of 300k base64 chars
        // (12M chars, past the old fixed 8M ceiling and two old count
        // steps) must not evict mid-turn on a 1M window; each such
        // batch cost 55-65k cached tokens on device.
        val history = (1..42).map { imgTool(it, base64Chars = 300_000) }
        val deferred = ContextHygiene.shrinkToolResults(history, maxImages = 2,
            deferImageEviction = true, contextTokens = 1_000_000)
        assertEquals(42, deferred.sumOf { it.imageData.size })
        // The turn-boundary pass batches once, down toward the low mark.
        val boundary = ContextHygiene.shrinkToolResults(deferred, maxImages = 2,
            contextTokens = 1_000_000)
        assertTrue(boundary.sumOf { it.imageData.size } < 42)
        assertEquals(1, boundary.last().imageData.size)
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
            CachePrefixLogger.hygieneChangeLabel(history, ContextHygiene.shrinkToolResults(history)))
        val images = (1..(2 + ContextHygiene.IMAGE_STEP)).map { imgTool(it) }
        assertEquals("imageEvicted",
            CachePrefixLogger.hygieneChangeLabel(images, ContextHygiene.shrinkToolResults(images, maxImages = 2)))
        val calm = (1..3).map { dump(it, chars = 100) }
        assertEquals(null,
            CachePrefixLogger.hygieneChangeLabel(calm, ContextHygiene.shrinkToolResults(calm)))
    }
}
