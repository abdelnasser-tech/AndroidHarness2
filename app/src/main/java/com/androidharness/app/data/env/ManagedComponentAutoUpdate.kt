package com.androidharness.app.data.env

/**
 * Shared gate for automatic updates of Harness-managed components
 * (CodeGraph, JADX MCP, GPU runtime converge). Pure so the decision is
 * unit-testable without Android, the network, or a running agent.
 *
 * The rules are deliberately conservative:
 * - auto-update only ever updates an existing install; it never installs
 *   a component the user did not choose to install;
 * - it never runs while the component is busy or an agent run / subagent
 *   is active, so a swap cannot land under a tool that is using it;
 * - attempts are throttled, and the caller records the attempt timestamp
 *   *before* trying, so a failing source is retried at most once per
 *   interval instead of on every foreground.
 */
internal object ManagedComponentAutoUpdate {
    const val INTERVAL_MS = 6L * 60 * 60 * 1000

    /** Every gate except the throttle, for callers that already throttled. */
    fun allowed(
        installed: Boolean,
        autoUpdateEnabled: Boolean,
        busy: Boolean,
        runsActive: Boolean,
    ): Boolean = installed && autoUpdateEnabled && !busy && !runsActive

    fun due(
        installed: Boolean,
        autoUpdateEnabled: Boolean,
        busy: Boolean,
        runsActive: Boolean,
        lastAttemptMs: Long,
        nowMs: Long,
        intervalMs: Long = INTERVAL_MS,
    ): Boolean =
        allowed(installed, autoUpdateEnabled, busy, runsActive) &&
            nowMs - lastAttemptMs >= intervalMs

    /**
     * Converge an existing install to the exact version/hash this build
     * bundles or pins (GPU runtime after an app update orphaned the old
     * hash-named library; JADX to its pin with the toggle off). There is no
     * toggle to consult: the target is fixed by the app the user already
     * updated to and verified by hash, so the only gates are that a prior
     * install exists ([staleInstallPresent] — never a first install, and a
     * deleted install stays deleted), nothing is busy or running, and the
     * attempt throttle.
     */
    fun convergeDue(
        staleInstallPresent: Boolean,
        busy: Boolean,
        runsActive: Boolean,
        lastAttemptMs: Long,
        nowMs: Long,
        intervalMs: Long = INTERVAL_MS,
    ): Boolean = due(
        installed = staleInstallPresent,
        autoUpdateEnabled = true,
        busy = busy,
        runsActive = runsActive,
        lastAttemptMs = lastAttemptMs,
        nowMs = nowMs,
        intervalMs = intervalMs,
    )
}
