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
    @Volatile var browserAiModeSettleMs: Int = 7_200
    @Volatile var browserCleanGoogleUa: Boolean = true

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
