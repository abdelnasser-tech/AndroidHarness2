package com.androidharness.app.agent

import com.androidharness.app.tools.ShellPolicy
import org.junit.Assert.*
import org.junit.Test

class RememberedGrantsTest {
    @Test fun revocationUpdatesEngineSet() {
        val store = RememberedGrants()
        val keys = store.start("chat", "/workspace")
        store.remember("chat", ShellPolicy.grantKey("shell", "ls -la"))
        assertTrue(ShellPolicy.isGranted("shell", "ls -la", keys))
        store.revoke(store.grants.value.single())
        assertFalse(ShellPolicy.isGranted("shell", "ls -la", keys))
        assertTrue(store.grants.value.isEmpty())
    }

    @Test fun revocationIsScopedToRunAndWorkspace() {
        val store = RememberedGrants()
        val a = store.start("a", "/a")
        val b = store.start("b", "/b")
        store.remember("a", "read_file")
        store.remember("b", "read_file")
        store.revoke(RememberedGrants.Grant("a", "/b", "read_file"))
        assertTrue(a.contains("read_file"))
        store.revoke(RememberedGrants.Grant("a", "/a", "read_file"))
        assertFalse(a.contains("read_file"))
        assertTrue(b.contains("read_file"))
    }

    @Test fun finishClearsGrantsAndLateApprovalDoesNotResurrectThem() {
        val store = RememberedGrants()
        val keys = store.start("a", "/a")
        store.remember("a", "read_file")
        store.finish("a")
        store.remember("a", "read_file")
        assertTrue(keys.isEmpty())
        assertTrue(store.grants.value.isEmpty())
    }

    @Test fun nextRunStartsWithoutPermissions() {
        val store = RememberedGrants()
        store.start("a", "/a")
        store.remember("a", "read_file")
        store.finish("a")
        assertTrue(store.start("a", "/a").isEmpty())
    }

    private class MemoryStore(var data: Map<String, Set<String>> = emptyMap()) : GrantPersistence {
        override fun load() = data
        override fun save(grants: Map<String, Set<String>>) { data = grants }
    }

    @Test fun alwaysIsSavedAndStartsTheNextRunApproved() {
        val disk = MemoryStore()
        val first = RememberedGrants(disk)
        first.start("a", "/a")
        assertTrue(first.remember("a", ShellPolicy.grantKey("shell", "ls -la")))
        first.finish("a")
        // A fresh process reads the same saved approvals.
        val second = RememberedGrants(disk)
        val keys = second.start("b", "/a")
        assertTrue(ShellPolicy.isGranted("shell", "ls -la", keys))
        assertTrue(second.grants.value.single().saved)
        assertTrue(second.start("c", "/elsewhere").isEmpty())
    }

    @Test fun confirmEverythingStartsWithoutSavedApprovals() {
        val store = RememberedGrants(MemoryStore(mapOf("/a" to setOf("read_file"))))
        assertTrue(store.start("a", "/a", useSaved = false).isEmpty())
        assertEquals(listOf("read_file"), store.grants.value.map { it.key })
    }

    @Test fun revokingASavedGrantRemovesItFromDiskAndRunningChats() {
        val disk = MemoryStore()
        val store = RememberedGrants(disk)
        val keys = store.start("a", "/a")
        store.remember("a", "read_file")
        store.revoke(store.grants.value.single())
        assertFalse(keys.contains("read_file"))
        assertTrue(disk.data.isEmpty())
        assertTrue(store.grants.value.isEmpty())
    }

    @Test fun revokeAllClearsOnlyThatWorkspace() {
        val disk = MemoryStore()
        val store = RememberedGrants(disk)
        val a = store.start("a", "/a")
        val b = store.start("b", "/b")
        store.remember("a", "read_file")
        store.remember("a", ShellPolicy.grantKey("shell", "ls -la")))
        store.remember("b", "read_file")
        store.revokeAll("/a")
        assertTrue(a.isEmpty())
        assertTrue(b.contains("read_file"))
        assertEquals(setOf("/b"), disk.data.keys)
    }

    @Test fun unsafeApprovalsLastOnlyForTheRun() {
        val disk = MemoryStore()
        val store = RememberedGrants(disk)
        val keys = store.start("a", "/a")
        assertFalse(store.remember("a", "shell#bash -c"))
        assertFalse(store.remember("a", "pkg_install"))
        assertTrue(keys.contains("shell#bash -c"))
        assertTrue(disk.data.isEmpty())
        store.finish("a")
        assertTrue(RememberedGrants(disk).start("b", "/a").isEmpty())
    }

    @Test fun savedKeysThatBecameUnsafeAreDroppedOnLoad() {
        val store = RememberedGrants(MemoryStore(mapOf("/a" to setOf("shell#sudo rm", "shell#ls -la", "write_file", "read_file"))))
        // Legacy shell keys (no backend/cwd) and legacy name-only mutating
        // grants are dropped on load; only the read-only name grant survives.
        assertEquals(listOf("read_file"), store.grants.value.map { it.key })
    }

    @Test fun policyKeepsBoundedCommandsAndRefusesOpenEndedOnes() {
        val ls = ShellPolicy.grantKey("shell", "ls -la")
        assertTrue(GrantPolicy.canSave("read_file"))
        assertTrue(GrantPolicy.canSave(ls))
        assertTrue(GrantPolicy.canSave(ShellPolicy.grantKey("shell_background", "ls -la")))
        assertTrue(GrantPolicy.canSave("workspace:p1:$ls"))
        // Mutating tools save only as exact-arguments keys, never by name.
        val deleteKey = com.androidharness.app.tools.ExactArgumentGrants.grantKey(
            "delete_file", kotlinx.serialization.json.buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive("a.txt"))
            })
        assertTrue(GrantPolicy.canSave(deleteKey))
        assertTrue(GrantPolicy.canSave("workspace:p1:$deleteKey"))
        assertFalse(GrantPolicy.canSave("write_file"))
        assertFalse(GrantPolicy.canSave("delete_file"))
        assertFalse(GrantPolicy.canSave("apply_patch"))
        assertFalse(GrantPolicy.canSave("browser_click"))
        assertFalse(GrantPolicy.canSave("mcp__docs__search"))
        assertFalse(GrantPolicy.canSave("delete_file#args:not-a-digest"))
        // Legacy shell keys without backend/cwd never persist.
        assertFalse(GrantPolicy.canSave("shell#ls -la"))
        assertFalse(GrantPolicy.canSave("shell_background#ls -la"))
        // Open-ended commands and exact-call network keys never persist.
        assertFalse(GrantPolicy.canSave(ShellPolicy.grantKey("shell", "git status")))
        assertFalse(GrantPolicy.canSave("shell#access=auto;cwd=.;git status"))
        assertFalse(GrantPolicy.canSave("shell#access=root;cwd=.;cat *"))
        assertFalse(GrantPolicy.canSave("shell#access=auto;cwd=.;pm list packages"))
        assertFalse(GrantPolicy.canSave("shell#npm run build"))
        assertFalse(GrantPolicy.canSave("shell#./gradlew test"))
        assertFalse(GrantPolicy.canSave("shell#ls -la; rm -rf x"))
        assertFalse(GrantPolicy.canSave("http_request"))
        assertFalse(GrantPolicy.canSave("http_request#once:abc123"))
        assertFalse(GrantPolicy.canSave("web_fetch"))
        assertFalse(GrantPolicy.canSave("browser_read"))
        assertFalse(GrantPolicy.canSave("shell#python3 -c"))
        assertFalse(GrantPolicy.canSave("shell#/bin/sh -c"))
        assertFalse(GrantPolicy.canSave("shell#rm -rf"))
        assertFalse(GrantPolicy.canSave("shell#curl https://example.com"))
        assertFalse(GrantPolicy.canSave("shell#"))
        assertFalse(GrantPolicy.canSave("device_owner_shell#pm list"))
        assertFalse(GrantPolicy.canSave("git_push"))
        assertFalse(GrantPolicy.canSave("github_create_pull_request"))
        assertFalse(GrantPolicy.canSave("android_sdk_install"))
        assertFalse(GrantPolicy.canSave("config:abc:$ls"))
        assertFalse(GrantPolicy.canSave("app_settings:call-1"))
    }
}
