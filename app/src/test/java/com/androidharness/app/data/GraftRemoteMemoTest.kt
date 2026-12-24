package com.androidharness.app.data

import com.androidharness.app.core.ImageData
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GraftRemoteMemoTest {
    @Test fun `success is encoded once and replayed identical`() = runBlocking {
        val memo = GraftRemoteMemo()
        var loads = 0
        val first = memo.load("https://example.com/a.png") { loads++; ImageData("image/jpeg", "aaa") }
        // A later load would return different bytes (host changed);
        // the graft already sent must not change.
        val replay = memo.load("https://example.com/a.png") { loads++; ImageData("image/jpeg", "bbb") }
        assertEquals(1, loads)
        assertSame(first, replay)
    }

    @Test fun `failure is frozen instead of flipping to success next turn`() = runBlocking {
        val memo = GraftRemoteMemo()
        var loads = 0
        assertNull(memo.load("https://example.com/a.png") { loads++; null })
        assertNull(memo.load("https://example.com/a.png") { loads++; ImageData("image/jpeg", "aaa") })
        assertEquals(1, loads)
    }

    @Test fun `distinct urls load independently`() = runBlocking {
        val memo = GraftRemoteMemo()
        assertEquals("a", memo.load("https://example.com/a.png") { ImageData("image/jpeg", "a") }?.base64)
        assertEquals("b", memo.load("https://example.com/b.png") { ImageData("image/jpeg", "b") }?.base64)
    }

    @Test fun `concurrent grafts of one url share a single load`() = runBlocking {
        val memo = GraftRemoteMemo()
        var loads = 0
        val results = (1..8).map {
            async { memo.load("https://example.com/a.png") { loads++; delay(10); ImageData("image/jpeg", "aaa") } }
        }.awaitAll()
        assertEquals(1, loads)
        assertTrue(results.all { it === results.first() })
    }

    @Test fun `lru eviction past entry bound reloads the eldest`() = runBlocking {
        val memo = GraftRemoteMemo(maxEntries = 2, maxChars = Int.MAX_VALUE)
        var loads = 0
        val loader: suspend () -> ImageData? = { loads++; ImageData("image/jpeg", "x") }
        memo.load("https://example.com/1.png", loader)
        memo.load("https://example.com/2.png", loader)
        memo.load("https://example.com/1.png", loader) // touch: 2 is now eldest
        memo.load("https://example.com/3.png", loader) // evicts 2
        assertEquals(3, loads)
        memo.load("https://example.com/1.png", loader)
        assertEquals(3, loads)
        memo.load("https://example.com/2.png", loader)
        assertEquals(4, loads)
    }

    @Test fun `char bound evicts older entries but keeps the newest`() = runBlocking {
        val memo = GraftRemoteMemo(maxEntries = 64, maxChars = 10)
        var loads = 0
        memo.load("https://example.com/1.png") { loads++; ImageData("image/jpeg", "123456") }
        memo.load("https://example.com/2.png") { loads++; ImageData("image/jpeg", "123456") }
        memo.load("https://example.com/2.png") { loads++; ImageData("image/jpeg", "other") }
        assertEquals(2, loads)
        memo.load("https://example.com/1.png") { loads++; ImageData("image/jpeg", "123456") }
        assertEquals(3, loads)
    }
}
