package com.androidharness.app.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionStartHookCacheTest {

    @Test
    fun `instructions replay for the same session workspace plugins and permission`() {
        SessionStartHookCache.clear()
        val key = SessionStartHookCache.key("s1", "/ws", "rea:2:session.start", "FULL_AUTO")
        assertNull(SessionStartHookCache.instructions(key))
        SessionStartHookCache.store(key, "plugin context")
        assertEquals("plugin context", SessionStartHookCache.instructions(key))
    }

    @Test
    fun `blank instructions are cached so hook-free sessions also skip`() {
        SessionStartHookCache.clear()
        val key = SessionStartHookCache.key("s1", "/ws", "p:0:", "FULL_AUTO")
        SessionStartHookCache.store(key, "")
        assertEquals("", SessionStartHookCache.instructions(key))
    }

    @Test
    fun `any key part changing refires session start`() {
        SessionStartHookCache.clear()
        val base = SessionStartHookCache.key("s1", "/ws", "p:1:session.start", "FULL_AUTO")
        SessionStartHookCache.store(base, "ctx")
        assertNull(SessionStartHookCache.instructions(
            SessionStartHookCache.key("s2", "/ws", "p:1:session.start", "FULL_AUTO")))
        assertNull(SessionStartHookCache.instructions(
            SessionStartHookCache.key("s1", "/other", "p:1:session.start", "FULL_AUTO")))
        assertNull(SessionStartHookCache.instructions(
            SessionStartHookCache.key("s1", "/ws", "p:2:session.start", "FULL_AUTO")))
        assertNull(SessionStartHookCache.instructions(
            SessionStartHookCache.key("s1", "/ws", "p:1:session.start", "FULL_ACCESS")))
    }
}
