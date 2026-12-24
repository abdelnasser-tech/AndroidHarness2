package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class ProcessGroupsTest {
    @Test fun `gobble caps head and tail counts total and never splits a surrogate pair`() {
        val text = "x".repeat(99) + "🙂" + "y".repeat(1_000)
        val into = StringBuffer()
        val state = GobbleState()
        gobbleStream(
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
            into, max = 100, state = state,
        )
        // Head+tail capture: pair in the dropped middle is gone
        // whole, never halved at either cut.
        assertTrue(into.toString().startsWith("x".repeat(50)))
        assertTrue(into.toString().endsWith("y".repeat(50)))
        assertTrue(into.toString().contains(
            "[output capped: showing first 50 and last 50 of 1101 chars; middle omitted]"))
        assertFalse(into.toString().contains("\uD83D"))
        assertEquals(text.length.toLong(), state.totalChars)
        assertTrue(state.truncated)

        val exact = StringBuffer()
        val exactState = GobbleState()
        gobbleStream(
            ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)),
            exact, max = 100, state = exactState,
        )
        assertEquals("hello", exact.toString())
        assertEquals(5L, exactState.totalChars)
        assertFalse(exactState.truncated)
    }

    @Test fun `joinGobblers waits for a draining pipe instead of a fixed cut`() {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val into = StringBuffer()
        val state = GobbleState()
        val gobbler = Thread { gobbleStream(input, into, max = 100_000, state = state) }
        gobbler.isDaemon = true
        gobbler.start()
        // Slow drip past the old fixed 300ms join: every chunk must
        // still be captured, so the snapshot is not scheduler-cut.
        val writer = Thread {
            repeat(10) {
                output.write("chunk-$it ".toByteArray(Charsets.UTF_8))
                output.flush()
                Thread.sleep(80)
            }
            output.close()
        }
        writer.isDaemon = true
        writer.start()
        joinGobblers(listOf(gobbler to state))
        assertEquals((0..9).joinToString("") { "chunk-$it " }, into.toString())
        assertFalse(state.truncated)
    }

    @Test fun `joinGobblers gives up on a silent pipe held open`() {
        val input = PipedInputStream(64 * 1024)
        val output = PipedOutputStream(input)
        val into = StringBuffer()
        val state = GobbleState()
        val gobbler = Thread { gobbleStream(input, into, max = 100_000, state = state) }
        gobbler.isDaemon = true
        gobbler.start()
        output.write("partial".toByteArray(Charsets.UTF_8))
        output.flush()
        val started = System.currentTimeMillis()
        joinGobblers(listOf(gobbler to state), idleMs = 200, maxMs = 5_000)
        val elapsed = System.currentTimeMillis() - started
        assertEquals("partial", into.toString())
        assertTrue("silent pipe must not stall the result: ${elapsed}ms", elapsed < 2_000)
        output.close()
    }
}
