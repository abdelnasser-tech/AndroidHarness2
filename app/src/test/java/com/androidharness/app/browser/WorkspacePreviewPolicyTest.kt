package com.androidharness.app.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePreviewPolicyTest {

    private val page = "https://harness.workspace/ws/index.html"

    @Test fun `workspace origin is exact`() {
        assertTrue(WorkspacePreviewPolicy.isWorkspaceOrigin(page))
        assertTrue(WorkspacePreviewPolicy.isWorkspaceOrigin("https://HARNESS.WORKSPACE/ws/a.css"))
        assertTrue(WorkspacePreviewPolicy.isWorkspaceOrigin("https://harness.workspace:443/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("http://harness.workspace/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("https://harness.workspace.evil.example/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("https://harness.workspace@evil.example/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("https://evil.example@harness.workspace/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("https://harness.workspace:8443/ws/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("https://example.com/"))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin(null))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin(""))
        assertFalse(WorkspacePreviewPolicy.isWorkspaceOrigin("not a url"))
    }

    @Test fun `workspace page may load only workspace and inline resources`() {
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "https://harness.workspace/ws/style.css"))
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "https://harness.workspace/other.js"))
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "data:image/png;base64,AAAA"))
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "blob:https://harness.workspace/1234"))
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "about:blank"))
        assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(page, "about:srcdoc"))
    }

    @Test fun `workspace page network exfiltration is denied on every scheme`() {
        for (url in listOf(
            "https://evil.example/collect?d=secret",
            "http://evil.example/collect",
            "ws://evil.example/socket",
            "wss://evil.example/socket",
            "https://cdn.jsdelivr.net/npm/eruda",
            "http://localhost:5173/api",
            "http://127.0.0.1:11434/api",
            "file:///data/data/com.androidharness.app2/files/secret",
            "content://com.androidharness.app2.provider/secret",
            "intent://evil.example/#Intent;scheme=https;end",
            "javascript:fetch('https://evil.example')",
            "https://harness.workspace@evil.example/collect",
            "https://harness.workspace.evil.example/collect",
            "",
            null,
        )) {
            assertTrue("expected block: $url", WorkspacePreviewPolicy.shouldBlockRequest(page, url))
            assertTrue("expected nav block: $url", WorkspacePreviewPolicy.shouldBlockNavigation(page, url))
        }
    }

    @Test fun `workspace page cannot navigate itself off origin but can navigate within`() {
        assertFalse(WorkspacePreviewPolicy.shouldBlockNavigation(page, "https://harness.workspace/ws/about.html"))
        assertTrue(WorkspacePreviewPolicy.shouldBlockNavigation(page, "https://evil.example/?d=secret"))
        assertTrue(WorkspacePreviewPolicy.shouldBlockNavigation(page, "http://localhost:3000/"))
    }

    @Test fun `explicit remote and dev server pages keep full network`() {
        for (remotePage in listOf(
            "https://example.com/app",
            "http://localhost:5173/",
            "http://127.0.0.1:8080/index.html",
            "about:blank",
            null,
        )) {
            assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(remotePage, "https://cdn.example/lib.js"))
            assertFalse(WorkspacePreviewPolicy.shouldBlockRequest(remotePage, "wss://example.com/socket"))
            assertFalse(WorkspacePreviewPolicy.shouldBlockNavigation(remotePage, "https://other.example/"))
        }
    }

    @Test fun `csp confines connect and subresources to self and inline`() {
        val csp = WorkspacePreviewPolicy.CONTENT_SECURITY_POLICY
        assertTrue(csp.contains("connect-src 'self' data: blob:"))
        assertTrue(csp.contains("default-src 'self' data: blob:"))
        assertTrue(csp.contains("form-action 'self'"))
        assertTrue(csp.contains("object-src 'none'"))
        assertFalse(csp.contains("http:"))
        assertFalse(csp.contains("https:"))
        assertFalse(csp.contains("*"))
    }
}
