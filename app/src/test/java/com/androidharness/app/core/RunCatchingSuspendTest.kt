package com.androidharness.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RunCatchingSuspendTest {
    @Test fun successAndFailureContained() = runBlocking {
        assertEquals(3, runCatchingSuspend { 3 }.getOrThrow())
        assertTrue(runCatchingSuspend { error("x") }.isFailure)
    }

    @Test fun cancellationRethrown() = runBlocking {
        try {
            runCatchingSuspend { throw CancellationException("stop") }
            fail("cancellation must rethrow")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }
}
