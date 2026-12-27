package com.androidharness.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Startup runCatching must rethrow CancellationException, contain the rest. */
class AppStartupCancellationTest {
    @Test
    fun cancellationRethrows() {
        try {
            runBlocking { runCatchingStartup { throw CancellationException("stop") } }
            fail("CancellationException was swallowed")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    @Test
    fun otherFailuresAreContained() {
        val result = runBlocking { runCatchingStartup { error("boom") } }
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test
    fun successPassesThrough() {
        val result = runBlocking { runCatchingStartup { 42 } }
        assertEquals(42, result.getOrNull())
    }
}
