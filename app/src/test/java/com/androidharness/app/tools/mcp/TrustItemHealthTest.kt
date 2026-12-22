package com.androidharness.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrustItemHealthTest {
    private fun server(name: String) = McpServerConfig(name, "npx", listOf("-y", name))
    private fun item(key: String, kind: TrustItemKind, name: String) = TrustItem(key, kind, name, "hash")

    @Test fun staticUnsupportedBadgesServerAndItsPluginBeforeAnyLaunch() {
        // episodic-memory and private-journal are Allowed yet cannot run:
        // approval and health are different facts, and both must show.
        val episodic = server("episodic_srv")
        val journal = server("journal_srv")
        val inputs = TrustHealthInputs(
            servers = listOf(episodic, journal),
            serverPlugin = mapOf("episodic_srv" to "episodic-memory", "journal_srv" to "private-journal"),
            staticReasons = mapOf(
                "episodic_srv" to "Unsupported on Android: onnxruntime-node, sqlite-vec has no Android build.",
                "journal_srv" to "Unsupported on Android: sharp has no Android build.",
            ),
        )
        val items = listOf(
            item("server:episodic_srv", TrustItemKind.SERVER, "episodic-memory"),
            item("plugin:episodic-memory", TrustItemKind.PLUGIN, "episodic-memory"),
            item("server:journal_srv", TrustItemKind.SERVER, "private-journal"),
            item("plugin:private-journal", TrustItemKind.PLUGIN, "private-journal"),
        )
        val health = TrustItemHealthResolver.resolve(items, inputs, emptyMap()) { it.name + "_ws_abc" }
        assertEquals(TrustHealthKind.UNSUPPORTED, health["server:episodic_srv"]?.kind)
        assertEquals(TrustHealthKind.UNSUPPORTED, health["plugin:episodic-memory"]?.kind)
        assertEquals(true, health["plugin:episodic-memory"]?.reason?.contains("onnxruntime-node"))
        assertEquals(TrustHealthKind.UNSUPPORTED, health["server:journal_srv"]?.kind)
        assertEquals(true, health["plugin:private-journal"]?.reason?.contains("sharp"))
    }

    @Test fun liveFailedStatusBadgesWithReasonAndUnsupportedWinsForPlugin() {
        val rea = server("rea_srv")
        val inputs = TrustHealthInputs(
            servers = listOf(rea),
            serverPlugin = mapOf("rea_srv" to "rea"),
        )
        val items = listOf(
            item("server:rea_srv", TrustItemKind.SERVER, "rea"),
            item("plugin:rea", TrustItemKind.PLUGIN, "rea"),
        )
        val failed = TrustItemHealthResolver.resolve(
            items, inputs,
            mapOf("rea_srv_ws_abc" to McpServerStatus("failed", error = "exit code 1")),
        ) { it.name + "_ws_abc" }
        assertEquals(TrustHealthKind.FAILED, failed["server:rea_srv"]?.kind)
        assertEquals("exit code 1", failed["plugin:rea"]?.reason)

        // A connected server with no static reason is quiet.
        val connected = TrustItemHealthResolver.resolve(
            items, inputs,
            mapOf("rea_srv_ws_abc" to McpServerStatus("connected", toolCount = 3)),
        ) { it.name + "_ws_abc" }
        assertNull(connected["server:rea_srv"])
        assertNull(connected["plugin:rea"])
    }

    @Test fun pluginUpdateFailureSurfacesWhenServersAreQuiet() {
        val rea = server("rea_srv")
        val inputs = TrustHealthInputs(
            servers = listOf(rea),
            serverPlugin = mapOf("rea_srv" to "rea"),
            pluginProblems = mapOf("rea" to "Plugin update failed: network. Open Plugins to retry the update."),
        )
        val items = listOf(
            item("server:rea_srv", TrustItemKind.SERVER, "rea"),
            item("plugin:rea", TrustItemKind.PLUGIN, "rea"),
        )
        val health = TrustItemHealthResolver.resolve(items, inputs, emptyMap()) { it.name }
        assertNull(health["server:rea_srv"])
        assertEquals(TrustHealthKind.FAILED, health["plugin:rea"]?.kind)
        assertEquals(true, health["plugin:rea"]?.reason?.contains("Open Plugins"))
    }

    @Test fun blockedAndConnectingStatusesDoNotBadgeAsHealth() {
        // Blocked is the trust state itself; connecting is not a failure.
        val srv = server("srv")
        val inputs = TrustHealthInputs(servers = listOf(srv), serverPlugin = mapOf("srv" to "p"))
        val items = listOf(item("server:srv", TrustItemKind.SERVER, "srv"))
        for (state in listOf("blocked", "connecting", "connected")) {
            val health = TrustItemHealthResolver.resolve(
                items, inputs, mapOf("srv" to McpServerStatus(state, error = "note")),
            ) { it.name }
            assertNull(state, health["server:srv"])
        }
    }
}
