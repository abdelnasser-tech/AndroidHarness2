package com.androidharness.app.tools.mcp

/**
 * Failures that retrying cannot fix: a package that is not in the registry,
 * a platform npm refuses, or a native dependency with no Android build.
 * These become a persistent unsupported state with a plain reason instead
 * of a 60 second retry loop that fails the same way every message.
 */
object McpFailurePolicy {
    /** Native dependencies known to ship no Android build. */
    val nativeOnlyDependencies = setOf(
        "onnxruntime-node",
        "sqlite-vec",
        "sharp",
        "better-sqlite3",
    )

    /** The native-only dependencies among [dependencies], sorted for display. */
    fun nativeDependencies(dependencies: Collection<String>): List<String> =
        dependencies.filter { it in nativeOnlyDependencies }.sorted()

    fun nativeReason(dependencies: List<String>): String =
        "Unsupported on Android: this server depends on ${dependencies.joinToString(", ")}, " +
            "which has no Android build. It will not be retried automatically."

    /**
     * A plain unsupported reason when [message] proves the failure is
     * terminal, or null when it may be transient (network, timeout, auth).
     */
    fun terminalReason(message: String?): String? {
        val text = message.orEmpty()
        if (text.isBlank()) return null
        val lower = text.lowercase()
        val native = nativeOnlyDependencies.filter { it in lower }
        if (native.isNotEmpty() && listOf(
                "cannot find module", "err_dlopen_failed", "invalid elf",
                "could not locate the bindings",
                "ebadplatform", "unsupported platform", "prebuild", "node-gyp",
                "gyp err", "exec format error", ".node",
            ).any { it in lower }
        ) return nativeReason(native.sorted())
        if ("ebadplatform" in lower || "unsupported platform" in lower ||
            "unsupported os" in lower || "unsupported cpu" in lower
        ) return "Unsupported on Android: npm refused this package for this platform (EBADPLATFORM). " +
            "It will not be retried automatically."
        if ("err_dlopen_failed" in lower || "invalid elf header" in lower) {
            return "Unsupported on Android: a native library in this server cannot load on this phone. " +
                "It will not be retried automatically."
        }
        val npm404 = Regex("(?i)npm (error|err!) code e404").containsMatchIn(text) ||
            Regex("(?i)404 not found.*registry\\.npmjs\\.org").containsMatchIn(text) ||
            Regex("(?i)registry\\.npmjs\\.org/\\S+.*404").containsMatchIn(text) ||
            "is not in this registry" in lower ||
            Regex("(?i)get https://registry\\.npmjs\\.org/\\S+ - 404").containsMatchIn(text)
        if (npm404) {
            return "Unsupported: the npm package this server names does not exist in the registry (404). " +
                "It will not be retried automatically. Reinstall the plugin to pick up a corrected source."
        }
        return null
    }

    fun isTerminal(message: String?): Boolean = terminalReason(message) != null
}
