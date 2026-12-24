package com.androidharness.app.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExactArgumentGrantsTest {

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun `mutating file browser and mcp tools require exact arguments`() {
        for (tool in listOf(
            "write_file", "edit_file", "multi_edit", "apply_patch",
            "delete_file", "move_file", "create_dir", "file_restore",
            "browser_navigate", "browser_click", "browser_type", "browser_eval",
            "copy_protected_file", "bg_kill", "git_commit", "git_checkout",
            "git_pull", "memory_write", "todo_write", "skill_manage",
            "reminder_set", "alarm_set", "timer_set", "create_artifact",
            "mcp__docs__search", "mcp__mail__send_message",
            // Publish/install/schedule tools and dynamic jadx tools:
            // never saved, but a for-this-run grant binds exact args.
            "git_push", "github_create_pull_request",
            "automation_create", "automation_manage",
            "pkg_install", "android_sdk_install", "jadx_load_apk",
        )) {
            assertTrue(tool, ExactArgumentGrants.requiresExactArguments(tool))
        }
        for (tool in listOf("read_file", "list_dir", "grep", "browser_get_dom", "web_search")) {
            assertFalse(tool, ExactArgumentGrants.requiresExactArguments(tool))
        }
    }

    @Test fun `different arguments produce different keys`() {
        val a = ExactArgumentGrants.grantKey("delete_file", args("""{"path":"a.txt"}"""))
        val b = ExactArgumentGrants.grantKey("delete_file", args("""{"path":"b.txt"}"""))
        assertNotEquals(a, b)
        // Content is bound too, not just the path.
        val write1 = ExactArgumentGrants.grantKey("write_file", args("""{"path":"a.txt","content":"one"}"""))
        val write2 = ExactArgumentGrants.grantKey("write_file", args("""{"path":"a.txt","content":"two"}"""))
        assertNotEquals(write1, write2)
        // Same tool name on an MCP server with different arguments differs.
        val send1 = ExactArgumentGrants.grantKey("mcp__mail__send", args("""{"to":"a@example.com","body":"hi"}"""))
        val send2 = ExactArgumentGrants.grantKey("mcp__mail__send", args("""{"to":"b@example.com","body":"hi"}"""))
        assertNotEquals(send1, send2)
        // Browser target is part of the approval.
        val click1 = ExactArgumentGrants.grantKey("browser_click", args("""{"selector":"#ok"}"""))
        val click2 = ExactArgumentGrants.grantKey("browser_click", args("""{"selector":"#delete"}"""))
        assertNotEquals(click1, click2)
    }

    @Test fun `identical arguments match regardless of key order`() {
        val a = ExactArgumentGrants.grantKey("move_file", args("""{"from":"a.txt","to":"b.txt","opts":{"overwrite":true,"tags":["x","y"]}}"""))
        val b = ExactArgumentGrants.grantKey("move_file", args("""{"opts":{"tags":["x","y"],"overwrite":true},"to":"b.txt","from":"a.txt"}"""))
        assertEquals(a, b)
        // Array order is meaningful and stays bound.
        val c = ExactArgumentGrants.grantKey("move_file", args("""{"from":"a.txt","to":"b.txt","opts":{"overwrite":true,"tags":["y","x"]}}"""))
        assertNotEquals(a, c)
    }

    @Test fun `key shape is a digest and validates`() {
        val key = ExactArgumentGrants.grantKey("delete_file", args("""{"path":"a.txt"}"""))
        assertTrue(key.startsWith("delete_file#args:"))
        assertTrue(ExactArgumentGrants.isExactKey("delete_file", key))
        assertFalse(ExactArgumentGrants.isExactKey("write_file", key))
        assertFalse(ExactArgumentGrants.isExactKey("delete_file", "delete_file"))
        assertFalse(ExactArgumentGrants.isExactKey("delete_file", "delete_file#args:xyz"))
        // The arguments themselves are not stored in the grant.
        assertFalse(key.contains("a.txt"))
    }

    @Test fun `legacy name-only grants never match mutating tools`() {
        assertFalse(ShellPolicy.isGranted("delete_file", null, setOf("delete_file")))
        assertFalse(ShellPolicy.isGranted("write_file", null, setOf("write_file")))
        assertFalse(ShellPolicy.isGranted("mcp__mail__send", null, setOf("mcp__mail__send")))
        assertFalse(ShellPolicy.isGranted("browser_click", null, setOf("browser_click")))
        assertFalse(ShellPolicy.isGranted("git_push", null, setOf("git_push")))
        assertFalse(ShellPolicy.isGranted("jadx_load_apk", null, setOf("jadx_load_apk")))
        // Read-only tools keep name-only grants.
        assertTrue(ShellPolicy.isGranted("read_file", null, setOf("read_file")))
    }
}
