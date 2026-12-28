package com.androidharness.app.agent

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamCoalescingTest {
    @Test
    fun streamFlushCoalescesWithinProfileFirstWindow() {
        assertTrue(RunManager.STREAM_FLUSH_MS in 50L..80L)
    }

    @Test
    fun multipleDeltasCoalesceIntoOneFlush() {
        val coalescer = StreamDeltaCoalescer()
        val published = mutableListOf<Pair<String?, String?>>()
        coalescer.appendText("Hel")
        coalescer.appendText("lo")
        coalescer.appendThinking("think")
        coalescer.appendThinking("ing")
        assertTrue(published.isEmpty())
        coalescer.flush { text, thinking -> published += text to thinking }
        coalescer.flush { text, thinking -> published += text to thinking }
        assertEquals(listOf("Hello" to "thinking"), published)
    }

    @Test
    fun cancelFinallyFlushDropsZeroChars() {
        val coalescer = StreamDeltaCoalescer()
        var published = ""
        try {
            coalescer.appendText("trailing ")
            coalescer.appendText("tail")
            throw IllegalStateException("stop")
        } catch (_: IllegalStateException) {
            coalescer.flush { text, _ -> published += text.orEmpty() }
        }
        assertEquals("trailing tail", published)
    }

    @Test
    fun concurrentFlushesPreserveStrictOrder() {
        val coalescer = StreamDeltaCoalescer()
        val published = StringBuilder()
        val firstApplyStarted = CountDownLatch(1)
        val releaseFirstApply = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            coalescer.appendText("A")
            val first = pool.submit {
                coalescer.flush { text, _ ->
                    firstApplyStarted.countDown()
                    assertTrue(releaseFirstApply.await(5, TimeUnit.SECONDS))
                    synchronized(published) { published.append(text) }
                }
            }
            assertTrue(firstApplyStarted.await(5, TimeUnit.SECONDS))
            val second = pool.submit {
                coalescer.appendText("B")
                coalescer.flush { text, _ -> synchronized(published) { published.append(text) } }
            }
            releaseFirstApply.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertEquals("AB", published.toString())
    }
}
