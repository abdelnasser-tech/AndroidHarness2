package com.androidharness.app

import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Search-provider setup for web_search/web_fetch, extracted from
 * [AppContainer] (god-object slice) with no behavior change: same
 * per-call resolution, key rotation rules, legacy-key migration, and
 * settings mirroring. [keys] and [settings] are declared earlier in
 * the container than the registry that first reads the setup, so they
 * are direct constructor values, exactly as the property reads
 * behaved before.
 */
class SearchSetupResolver(
    private val keys: com.androidharness.app.data.KeyStoreManager,
    private val settings: com.androidharness.app.data.SettingsRepository,
) {
    private val webSearchProvider = AtomicReference("keyless")
    private val disabledSearchProviders = AtomicReference<Set<String>>(emptySet())
    private val searchKeyMigrated = AtomicBoolean(false)

    /**
     * Every search provider web_search may use, resolved per call so Settings changes
     * apply to the very next search without a restart. Tool descriptions read this
     * without rotating keys so listing the tools does not skip a key's turn.
     */
    val setup: com.androidharness.app.tools.SearchSetup
        get() = buildSetup(disabledSearchProviders.get(), rotate = false)

    /** The provider web_fetch borrows page extraction from: Tavily when it is on, else the first ready one. */
    val apiConfig: com.androidharness.app.tools.SearchApiConfig?
        get() = setup.let { it.config("tavily") ?: it.apis.firstOrNull() }

    private fun buildSetup(disabled: Set<String>, rotate: Boolean): com.androidharness.app.tools.SearchSetup {
        val apis = com.androidharness.app.tools.SearchProviders.apis.filter { it.id !in disabled }.mapNotNull { info ->
            apiConfigFor(info.id, rotate).takeIf { it.keys.isNotEmpty() || info.sharedKey != null }
        }
        return com.androidharness.app.tools.SearchSetup(
            apis,
            keyless = com.androidharness.app.tools.SearchProviders.KEYLESS !in disabled,
            disabled = disabled,
        )
    }

    /**
     * Enabled keys in stable order: last-successful key first, the rest are
     * failover. Tool descriptions read it without [rotate] so they do not skip a turn.
     */
    private fun apiConfigFor(provider: String, rotate: Boolean = true): com.androidharness.app.tools.SearchApiConfig {
        val pool = runCatching { keys.searchKeyPool(provider) }.getOrNull()
            ?: return com.androidharness.app.tools.SearchApiConfig(provider, keys.searchApiKey(provider).orEmpty())
        val ordered = (if (rotate) com.androidharness.app.llm.RotatingKeyProvider.orderedKeys("search:$provider", pool)
            else pool.keys.filter { it.enabled }).map { it.value }
        return com.androidharness.app.tools.SearchApiConfig(provider, ordered.firstOrNull().orEmpty(), ordered.drop(1))
    }

    suspend fun resolveSetup(): com.androidharness.app.tools.SearchSetup {
        val current = settings.settings.first()
        keys.migrateLegacySearchKey(current.webSearchProvider)
        webSearchProvider.set(current.webSearchProvider)
        disabledSearchProviders.set(current.disabledSearchProviders)
        hydrateSearchControls(current)
        return buildSetup(current.disabledSearchProviders, rotate = true)
    }

    suspend fun resolveApiConfig(): com.androidharness.app.tools.SearchApiConfig? =
        resolveSetup().let { it.config("tavily") ?: it.apis.firstOrNull() }

    /** Mirrors a settings emission into the search state, as the container collector did. */
    fun onSettings(value: com.androidharness.app.data.AppSettings) {
        // The search key store moved to per-provider slots; attribute
        // the pre-split key to whichever provider was active first.
        if (searchKeyMigrated.compareAndSet(false, true)) {
            keys.migrateLegacySearchKey(value.webSearchProvider)
        }
        webSearchProvider.set(value.webSearchProvider)
        disabledSearchProviders.set(value.disabledSearchProviders)
        hydrateSearchControls(value)
    }

    private fun hydrateSearchControls(value: com.androidharness.app.data.AppSettings) {
        com.androidharness.app.tools.SearchControls.applySettings(
            engineCount = value.searchTrioEngineCount,
            count = value.searchTrioCount,
            maxAttempts = value.searchTrioMaxAttempts,
            aiMode = value.serpApiAiMode,
            autoMode = value.serpApiAutoMode,
            settleMs = value.browserAiModeSettleMs,
            searchMore = value.searchMoreNudge,
            maxIntelligence = value.maxIntelligenceNudge,
            cleanGoogleUa = value.browserCleanGoogleUa,
            jsEnabled = value.browserJsEnabled,
            domStorage = value.browserDomStorage,
            thirdPartyCookies = value.browserThirdPartyCookies,
            uaMode = value.browserUaMode,
            allowPopups = value.browserAllowPopups,
            timeoutMs = value.browserTimeoutMs,
            readMaxChars = value.browserReadMaxChars,
        )
    }
}
