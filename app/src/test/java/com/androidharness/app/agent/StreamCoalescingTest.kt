package com.androidharness.app.agent

import org.junit.Assert.assertTrue
import org.junit.Test

class StreamCoalescingTest {
    @Test
    fun streamFlushCoalescesWithinProfileFirstWindow() {
        // 16 ms published full streaming state about 62 times per second.
        // Keep the coalescing window in the 50 to 80 ms range: visible
        // paced reveal is already near 20 updates per second, and boundary
        // events flush immediately.
        assertTrue(RunManager.STREAM_FLUSH_MS in 50L..80L)
    }
}
