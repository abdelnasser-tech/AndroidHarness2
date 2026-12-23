package com.androidharness.app.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamPingIntervalTest {
    @Test fun streamingClientPingsToSurfaceDeadMappings() {
        // Dead NAT/firewall mappings otherwise look like a silent-but-open
        // socket until the stall guard fires minutes later.
        assertEquals(25_000, ProviderFactory.client.pingIntervalMillis)
    }
}
