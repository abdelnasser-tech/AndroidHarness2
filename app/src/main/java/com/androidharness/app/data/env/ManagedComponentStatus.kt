package com.androidharness.app.data.env

/**
 * One plain status line per Harness-managed component, rendered into the
 * env_status tool result (never the frozen prompt, so it cannot churn the
 * cache prefix). Pure and unit-tested: gathering lives in HarnessApp.
 *
 * [mode] is the honest update story for the component: AUTO when it updates
 * itself under its existing toggle/policy, MANUAL when only the user starts
 * an update (with the reason in [note]), and CONVERGE when an existing
 * install is brought to the exact version/hash this build bundles or pins
 * (JADX with its toggle off, the GPU runtime after an app update).
 */
data class ManagedComponentLine(
    val name: String,
    /** Installed version, or null when not installed. */
    val installed: String? = null,
    /** Newest version a check has seen, when known. */
    val latest: String? = null,
    val updateAvailable: Boolean = false,
    val mode: Mode = Mode.MANUAL,
    /** Epoch ms of the last automatic check/attempt; 0 when never/unknown. */
    val lastCheckMs: Long = 0,
    val note: String? = null,
) {
    enum class Mode { AUTO, MANUAL, CONVERGE }

    fun render(nowMs: Long): String = buildString {
        append(name).append(": ")
        // T7: a blank or placeholder 0.0.0 version is not a version.
        // env_status must say the version is unrecorded, never invent
        // one (PluginIdentity applies the same rule to plugins).
        append(when {
            installed == null -> "not installed"
            installed.isBlank() || installed.trim() == "0.0.0" ->
                "installed (version not recorded)"
            else -> "installed ${installed.trim()}"
        })
        latest?.trim()?.takeIf { it.isNotEmpty() && it != "0.0.0" }
            ?.let { append(", latest known $it") }
        if (updateAvailable) append(", update available")
        append(", updates: ").append(when (mode) {
            Mode.AUTO -> "automatic"
            Mode.MANUAL -> "manual"
            Mode.CONVERGE -> "automatic to the version this build bundles"
        })
        if (lastCheckMs > 0) append(", last checked ").append(age(lastCheckMs, nowMs))
        note?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
    }

    companion object {
        /** Coarse relative age; exact timestamps are noise in a status line. */
        fun age(atMs: Long, nowMs: Long): String {
            val delta = nowMs - atMs
            return when {
                delta < 0 -> "just now"
                delta < 60_000 -> "just now"
                delta < 60 * 60_000 -> "${delta / 60_000}m ago"
                delta < 24 * 60 * 60_000 -> "${delta / (60 * 60_000)}h ago"
                else -> "${delta / (24 * 60 * 60_000)}d ago"
            }
        }
    }
}
