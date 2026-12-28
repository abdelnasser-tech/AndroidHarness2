package com.androidharness.app.tools

/**
 * Runtime search & browser AI Mode controls populated from SettingsRepository.
 * Read at tool-execution time only — zero prompt/schema mutations, preserving
 * prompt-cache stability across turns.
 */
object SearchControls {
    @Volatile var trioEngineCount: Int = 3
    @Volatile var trioCount: Int = 10
    @Volatile var trioMaxAttempts: Int = 3
    @Volatile var serpApiAiMode: Boolean = false
    /** When true, SerpApi chooses google_ai_mode vs google per query at runtime (cache-safe). */
    @Volatile var serpApiAutoMode: Boolean = false

    fun useSerpApiAiMode(query: String, hasFreshness: Boolean = false): Boolean {
        if (!serpApiAutoMode) return serpApiAiMode
        if (hasFreshness) return false
        val q = query.trim().lowercase()
        val exactMarkers = listOf("\"", "site:", "filetype:", "inurl:", "http://", "https://", "github.com",
            "changelog", "release notes", "sha256", "checksum", "pricing", "price", "error", "stacktrace", "api docs")
        if (exactMarkers.any { it in q }) return false
        val synthesisMarkers = listOf("why ", "how ", "explain", "compare", " vs ", "best ", "recommend",
            "troubleshoot", "debug", "difference between", "pros and cons", "should i", "worth it")
        if (synthesisMarkers.any { it in q }) return true
        return q.split(Regex("\\s+")).size >= 5
    }
    
    @Volatile var browserAiModeSettleMs: Int = 7_200
    @Volatile var browserCleanGoogleUa: Boolean = true
    @Volatile var browserJsEnabled: Boolean = true
    @Volatile var browserDomStorage: Boolean = true
    @Volatile var browserThirdPartyCookies: Boolean = true
    /** 0 = clean mobile on Google (default), 1 = desktop Chrome, 2 = default WebView UA + AndroidHarnessAgent/1.0 */
    @Volatile var browserUaMode: Int = 0
    @Volatile var browserAllowPopups: Boolean = true
    @Volatile var browserTimeoutMs: Long = 20_000L
    @Volatile var browserReadMaxChars: Int = 20_000
    @Volatile var browserClearCacheRequested: Boolean = false
    @Volatile var searchMoreNudge: Boolean = false
    /** Ephemeral-tail deep-debug / max-intelligence nudge (opt-in, default false so tail byte tests stay green). */
    @Volatile var maxIntelligenceNudge: Boolean = false
    
    /** Hydrate every runtime control from persisted settings after restart or import. */
    fun applySettings(
        engineCount: Int, count: Int, maxAttempts: Int,
        aiMode: Boolean, autoMode: Boolean, settleMs: Int,
        searchMore: Boolean, maxIntelligence: Boolean,
        cleanGoogleUa: Boolean, jsEnabled: Boolean, domStorage: Boolean,
        thirdPartyCookies: Boolean, uaMode: Int, allowPopups: Boolean,
        timeoutMs: Long, readMaxChars: Int,
    ) {
        trioEngineCount = engineCount.coerceIn(1, 3)
        trioCount = count.coerceIn(3, 20)
        trioMaxAttempts = maxAttempts.coerceIn(1, 3)
        serpApiAiMode = aiMode
        serpApiAutoMode = autoMode
        browserAiModeSettleMs = settleMs.coerceIn(0, 20_000)
        searchMoreNudge = searchMore
        maxIntelligenceNudge = maxIntelligence
        browserCleanGoogleUa = cleanGoogleUa
        browserJsEnabled = jsEnabled
        browserDomStorage = domStorage
        browserThirdPartyCookies = thirdPartyCookies
        browserUaMode = uaMode.coerceIn(0, 2)
        browserAllowPopups = allowPopups
        browserTimeoutMs = timeoutMs.coerceIn(5_000L, 60_000L)
        browserReadMaxChars = readMaxChars.coerceIn(1_000, 60_000)
    }

    fun apply(
        engineCount: Int = trioEngineCount,
        count: Int = trioCount,
        maxAttempts: Int = trioMaxAttempts,
        aiMode: Boolean = serpApiAiMode,
        settleMs: Int = browserAiModeSettleMs,
        cleanGoogleUa: Boolean = browserCleanGoogleUa,
    ) {
        trioEngineCount = engineCount.coerceIn(1, 3)
        trioCount = count.coerceIn(3, 20)
        trioMaxAttempts = maxAttempts.coerceIn(1, 3)
        serpApiAiMode = aiMode
        browserAiModeSettleMs = settleMs.coerceIn(0, 20_000)
        browserCleanGoogleUa = cleanGoogleUa
    }
}
