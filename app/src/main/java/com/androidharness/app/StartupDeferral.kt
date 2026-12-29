package com.androidharness.app

import android.os.SystemClock
import android.util.Log

/**
 * Cold-start deferral policy (4.1-168). On a fresh open the resume
 * burst (MCP warm-up, 9Router and managed/plugin update checks, app
 * update check, backup migration, keepalive recovery) used to fire
 * all at once on or beside the main thread while the first chat was
 * composing, lagging AH2 for seconds and starving background audio.
 * Every item still runs automatically on foreground; only its start
 * is staggered until after the first frame settles. Prompt, tool
 * schema, tool order, routing, and settings are untouched.
 */
internal object StartupDeferral {
    const val TAG = "AH2Startup"

    /** Keepalive recovery and backup migration: prompt, off main. */
    const val RECOVERY_DELAY_MS = 1_000L

    /** MCP warm-up: short, so tools are ready before a normal first run. */
    const val MCP_WARM_DELAY_MS = 2_000L

    /** 9Router update check (server autostart itself is not deferred). */
    const val NINE_ROUTER_CHECK_DELAY_MS = 6_000L

    /** App update check, measured from resume. */
    const val APP_UPDATE_DELAY_MS = 8_000L

    /** Managed-component update checks (CodeGraph, JADX, GPU). */
    const val MANAGED_CHECK_DELAY_MS = 10_000L

    /** Plugin auto-update check. */
    const val PLUGIN_CHECK_DELAY_MS = 15_000L

    /** The staggered foreground schedule, in firing order. */
    val foregroundSchedule: List<Pair<String, Long>> = listOf(
        "recovery" to RECOVERY_DELAY_MS,
        "mcp-warm" to MCP_WARM_DELAY_MS,
        "nine-router-check" to NINE_ROUTER_CHECK_DELAY_MS,
        "app-update" to APP_UPDATE_DELAY_MS,
        "managed-check" to MANAGED_CHECK_DELAY_MS,
        "plugin-check" to PLUGIN_CHECK_DELAY_MS,
    )

    fun nowMs(): Long = SystemClock.elapsedRealtime()

    /** Logcat timing line so a cold start can be measured, not guessed. */
    fun mark(label: String, startMs: Long) {
        Log.i(TAG, "$label took ${nowMs() - startMs}ms")
    }

    fun mark(label: String) {
        Log.i(TAG, label)
    }

    /** Run [block] and log how long it took. No behavior change. */
    inline fun <T> timed(label: String, block: () -> T): T {
        val start = nowMs()
        val result = block()
        mark(label, start)
        return result
    }
}
