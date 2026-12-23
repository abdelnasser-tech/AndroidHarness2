package com.androidharness.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkTest {
    @Test fun `failures record per area and clear on success`() {
        BackgroundWork.record("codegraph", "deferred: metered network")
        BackgroundWork.record("jadx", RuntimeException("HTTP 503"))
        assertEquals("deferred: metered network", BackgroundWork.failures.value["codegraph"])
        assertEquals("HTTP 503", BackgroundWork.failures.value["jadx"])
        BackgroundWork.clear("codegraph")
        assertFalse(BackgroundWork.failures.value.containsKey("codegraph"))
        assertTrue(BackgroundWork.failures.value.containsKey("jadx"))
        BackgroundWork.clear("jadx")
    }

    @Test fun `cancellation is not recorded as a failure`() {
        BackgroundWork.record("deploy", kotlinx.coroutines.CancellationException("gone"))
        assertFalse(BackgroundWork.failures.value.containsKey("deploy"))
    }
}
