package com.androidharness.app.data.env

import org.junit.Assert.*
import org.junit.Test

class CapabilityModelTest {
    private fun snapshot(
        rootReady: Boolean = true, rootAllowed: Boolean = true, mode: String = "Both",
        mcp: List<CapabilitySnapshot.McpLine> = emptyList(),
    ) = CapabilitySnapshot(
        accessMode = mode, rootReady = rootReady, rootState = if (rootReady) "Ready" else "Unavailable",
        rootAllowed = rootAllowed, temporaryRoot = true, shizukuReady = true, shizukuUid = 2000,
        dhizukuState = "NOT_INSTALLED", paused = false, phoneControlAllowed = true,
        linuxReady = true, storageGranted = true, mcp = mcp,
        jadxVersion = "0.9.0", jadxEnabled = true, codeGraphVersion = "1.0",
    )

    @Test fun usableRootStatesAutoRoutingAndCopyOut() {
        val text = snapshot().render()
        assertTrue(text.contains("auto-routes to root"))
        assertTrue(text.contains("copy_protected_file"))
        assertTrue(text.contains("copy a database or store out before parsing"))
        assertTrue(text.contains("Verified UIDs per transport: direct root=0"))
        assertTrue(text.contains("Shizuku/Wireless ADB=2000"))
        assertTrue(text.contains("dumpsys package <pkg>"))
        assertTrue(text.contains("/proc/1/root<dataDir>"))
        assertTrue(text.contains("live copy"))
        assertFalse(text.contains("Read other apps' private data:"))
    }

    @Test fun connectedButNotAllowedNamesExactUnlock() {
        val text = snapshot(rootAllowed = false).render()
        assertTrue(text.contains("not allowed for this project/chat"))
        assertTrue(text.contains("enables root use for this chat/project"))
    }

    @Test fun normalModeNeverClaimsRoot() {
        val text = snapshot(mode = "Normal").render()
        assertTrue(text.contains("access mode is Normal"))
        assertFalse(snapshot(mode = "Normal").rootUsable)
    }

    @Test fun failedMcpIsCannotWithReason() {
        val text = snapshot(mcp = listOf(
            CapabilitySnapshot.McpLine("rea", "connected", 285),
            CapabilitySnapshot.McpLine("episodic-memory", "failed", 0, "native deps have no Android build"),
        )).render()
        assertTrue(text.contains("rea: connected, 285 tools"))
        assertTrue(text.contains("Use MCP server episodic-memory"))
        assertTrue(text.contains("native deps have no Android build"))
    }

    @Test fun conversationRecallNamedWithExactToolsAndUnlock() {
        val on = snapshot().render()
        assertTrue(on.contains("search_chats (chat history search)"))
        assertTrue(on.contains("available in Chat and Code"))
        assertFalse(on.contains("Search other chats:"))
        val off = snapshot().copy(chatRecallEnabled = false).render()
        assertTrue(off.contains("Conversation recall: off for this session"))
        assertTrue(off.contains("Search other chats:"))
        assertTrue(off.contains("enables personalization"))
    }

    @Test fun chatSectionNeverClaimsPluginsActiveHere() {
        val plugins = listOf(
            "not active in Chat (plugins apply in Code chats; do not use here): demo 1.0")
        val chat = snapshot().copy(plugins = plugins, chatSection = true).render()
        assertTrue(chat.contains("not active in Chat"))
        assertTrue(chat.contains("none is active in this Chat"))
        assertFalse(chat.contains("used automatically when relevant"))
        val code = snapshot().copy(plugins = plugins).render()
        assertTrue(code.contains("used automatically when relevant"))
    }

    @Test fun renderDerivesFromSnapshotSoStaleStateCannotPersist() {
        val before = snapshot(rootReady = false).render()
        val after = snapshot(rootReady = true).render()
        assertTrue(before.contains("direct root is not connected"))
        assertFalse(after.contains("direct root is not connected"))
        assertNotEquals(before, after)
    }

    @Test fun shellRoutesReportedPerUidAndNeverMissingFromOnePath() {
        val text = snapshot().copy(
            appVersion = "4.1-57 (97)", linuxPackageCount = 146,
            linuxPrefix = "/data/data/com.androidharness.app2/files/linux",
            tmpPrefix = "/data/local/tmp/androidharness/com.androidharness.app2/linux",
            tmpDeployed = false,
        ).render()
        assertTrue(text.contains("App version: 4.1-57 (97)"))
        assertTrue(text.contains("146 packages, same installedPackages record Settings shows"))
        assertTrue(text.contains("app Linux shell and direct root both use the app prefix"))
        assertTrue(text.contains("bare /system/bin/sh with no toolchain PATH"))
        assertTrue(text.contains("UID 2000 cannot enter app-private storage"))
        assertTrue(text.contains("missing in one route is not installed only if"))
        assertTrue(text.contains("not on PATH, not executable under that UID"))
    }

    @Test fun selfModelNamesHierarchyUidProbeScreenshotAndBackup() {
        val text = snapshot().copy(
            selectedModel = "Meta / muse-ember-1.1",
            backupSummary = "enabled=true, state=queued, retryDue=true",
            notificationsAllowed = true, batteryExempt = false,
        ).render()
        assertTrue(text.contains("AndroidHarness 2 (AH2), Abdelnasser fork"))
        assertTrue(text.contains("Unlimited by design, no artificial caps"))
        assertTrue(text.contains("UI automation is a last resort, not forbidden"))
        assertTrue(text.contains("env_status is the source of truth"))
        assertTrue(text.contains("capability manifest in the identity section"))
        assertTrue(text.contains("directly visible"))
        assertTrue(text.contains("deferred-index name is loadable with tool_search"))
        assertTrue(text.contains("carded deterministically"))
        assertTrue(text.contains("Route hierarchy"))
        assertTrue(text.contains("UI automation only as a last resort"))
        assertTrue(text.contains("dropped to that UID"))
        assertTrue(text.contains("owner-match counters before and after"))
        assertTrue(text.contains("DoH, DoT, QUIC"))
        assertTrue(text.contains("Never save a screenshot and claim it is unread"))
        assertTrue(text.contains("state=queued"))
        assertTrue(text.contains("force-stop blocks background work"))
        assertTrue(text.contains("not on PATH, wrong UID, permission denied"))
    }

    @Test fun managedComponentsRenderOnlyWhenGathered() {
        assertFalse(snapshot().render().contains("Managed components and how each updates"))
        val now = 1_000L * 60 * 60 * 1000
        val text = snapshot().copy(
            nowMs = now,
            managedComponents = listOf(
                ManagedComponentLine("CodeGraph", installed = "1.6.7", latest = "1.7.0",
                    updateAvailable = true, mode = ManagedComponentLine.Mode.AUTO,
                    lastCheckMs = now - 60 * 60_000),
                ManagedComponentLine("Linux toolchain", installed = "42 packages",
                    mode = ManagedComponentLine.Mode.MANUAL),
            ),
        ).render()
        assertTrue(text.contains("Managed components and how each updates"))
        assertTrue(text.contains("never a first install and never during a run"))
        assertTrue(text.contains("CodeGraph: installed 1.6.7, latest known 1.7.0, update available, updates: automatic, last checked 1h ago"))
        assertTrue(text.contains("Linux toolchain: installed 42 packages, updates: manual"))
    }

    @Test fun privilegedShellPlanByRoute() {
        assertEquals(PrivilegedShellPlan.Route.DEPLOYED_TMP,
            PrivilegedShellPlan.decide(linuxReady = true, deployed = true, uid = 2000))
        assertEquals(PrivilegedShellPlan.Route.APP_PREFIX_ROOT_UID,
            PrivilegedShellPlan.decide(linuxReady = true, deployed = false, uid = 0))
        assertEquals(PrivilegedShellPlan.Route.BARE_SH,
            PrivilegedShellPlan.decide(linuxReady = true, deployed = false, uid = 2000))
        assertEquals(PrivilegedShellPlan.Route.BARE_SH,
            PrivilegedShellPlan.decide(linuxReady = true, deployed = false, uid = null))
        assertEquals(PrivilegedShellPlan.Route.BARE_SH,
            PrivilegedShellPlan.decide(linuxReady = false, deployed = true, uid = 0))
    }

    @Test fun enabledPluginsAutoUseGuidanceAndDisabledNamed() {
        val text = snapshot().copy(plugins = listOf(
            "claude-api rev 719bc4d",
            "old-plugin 1.0 (disabled)",
            "broken-plugin 2.0 [tool node: failed, install exited 1] [update failed: network]",
        )).render()
        assertTrue(text.contains("used automatically when relevant, without the user naming them"))
        assertTrue(text.contains("load a deferred plugin or MCP tool with tool_search"))
        assertTrue(text.contains("Disabled, pending-approval, or failed plugins are not used"))
        assertTrue(text.contains("old-plugin 1.0 (disabled)"))
        assertTrue(text.contains("tool node: failed"))
        assertTrue(text.contains("Approval is only for installing, updating, managing, or building"))
    }
}
