package com.androidharness.app.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.androidharness.app.llm.HarnessProvider
import com.androidharness.app.llm.CatalogSyncState
import com.androidharness.app.llm.ModelCatalog
import com.androidharness.app.llm.ModelCatalogSync
import com.androidharness.app.llm.ModelEntry
import com.androidharness.app.llm.ProviderApiKey
import com.androidharness.app.llm.ProviderKeyPool
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.effectiveApiKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.providerStore by preferencesDataStore(name = "providers")

class ProviderRepository(
    private val context: Context,
    private val keys: KeyStoreManager,
    private val localModels: com.androidharness.app.local.LocalModelManager,
    private val chatGpt: com.androidharness.app.chatgpt.ChatGptAccounts,
    private val settings: SettingsRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val listKey = stringPreferencesKey("provider_list")
    private val headersRevision = longPreferencesKey("provider_headers_revision")
    private val catalogRefreshLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    val providers: Flow<List<ProviderConfig>> = kotlinx.coroutines.flow.combine(context.providerStore.data, localModels.installed, chatGpt.state) { prefs, installed, accounts ->
        HarnessProvider.restoreModels(harnessModels(prefs))
        val saved = prefs[listKey]?.let { raw ->
            runCatching {
                json.decodeFromString(ListSerializer(ProviderConfig.serializer()), raw)
            }.getOrDefault(emptyList())
        } ?: emptyList()
        val harnessCustom = prefs[customModelsKey(HarnessProvider.ID)]?.let { raw ->
            runCatching {
                json.decodeFromString<List<ModelEntry>>(raw)
            }.getOrDefault(emptyList())
        }?.map { it.id }?.toSet().orEmpty()
        HarnessProvider.customModelIds = harnessCustom
        accounts.accounts.filter { it.connected && it.models.isNotEmpty() }.map { it.config() } +
            listOf(HarnessProvider.config.copy(model = HarnessProvider.sanitize(saved.firstOrNull { it.id == HarnessProvider.ID }?.model, harnessCustom))) + saved.filterNot { it.id == HarnessProvider.ID || com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it.id) || com.androidharness.app.local.LocalModelCatalog.isLocal(it.id) || it.baseUrl.startsWith("local://") } + localModels.configs(installed)
    }.combine(settings.settings) { available, saved ->
        ProviderListPreferences.apply(available.map { config ->
            if (com.androidharness.app.llm.ProviderHeaders.editable(config)) config.copy(headers = keys.providerHeaders(config.id)) else config
        }, saved.providerOrder, saved.disabledProviderIds)
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = settings.setProviderEnabled(id, enabled)

    /**
     * Drop generated "(restored)" display suffixes where the original name is free.
     * Only the name changes: provider ids, keys, catalogs, selections, and cache
     * identity are keyed by id or model and are not touched.
     */
    suspend fun stripRestoredSuffixes(): Int {
        val providers = current()
        val renames = SettingsBackupPolicy.restoredSuffixRenames(providers)
        if (renames.isEmpty()) return 0
        save(providers.map { provider -> renames[provider.id]?.let { provider.copy(name = it) } ?: provider })
        return renames.size
    }

    suspend fun move(id: String, direction: Int, visibleIds: List<String>) =
        settings.moveProvider(id, direction, providers.first().map { it.id }, visibleIds)

    /**
     * Fetched model catalogs per provider id, persisted so the pickers show
     * every model a provider offers without refetching on each open. Custom
     * models added by the user merge at the top of each list.
     */
    val catalogs: Flow<Map<String, List<ModelEntry>>> = kotlinx.coroutines.flow.combine(context.providerStore.data, localModels.installed, chatGpt.state) { prefs, installed, accounts ->
        val catalogMap = prefs.asMap().asSequence()
            .filter { it.key.name.startsWith(CATALOG_PREFIX) }
            .mapNotNull { (key, value) ->
                val providerId = key.name.removePrefix(CATALOG_PREFIX)
                runCatching {
                    json.decodeFromString(ListSerializer(ModelEntry.serializer()), value as String)
                }.getOrNull()?.let { providerId to it }
            }
            .toMap().toMutableMap()

        catalogMap[HarnessProvider.ID] = harnessModels(prefs)

        prefs.asMap().asSequence()
            .filter { it.key.name.startsWith(CUSTOM_MODELS_PREFIX) }
            .forEach { (key, value) ->
                val providerId = key.name.removePrefix(CUSTOM_MODELS_PREFIX)
                val customList = runCatching {
                    json.decodeFromString(ListSerializer(ModelEntry.serializer()), value as String)
                }.getOrDefault(emptyList())
                if (customList.isNotEmpty()) {
                    val fetched = catalogMap[providerId].orEmpty()
                    val enriched = customList.map { custom -> fetched.firstOrNull { it.id == custom.id }?.let { reported ->
                        reported.copy(custom = true, reasoning = reported.reasoning ?: custom.reasoning,
                            note = custom.note ?: reported.note)
                    } ?: custom }
                    val base = fetched.filterNot { baseEntry ->
                        customList.any { it.id == baseEntry.id }
                    }
                    catalogMap[providerId] = enriched + base
                }
            }

        localModels.configs(installed).forEach { config ->
            catalogMap[config.id] = listOf(ModelEntry(config.model, reasoning = false, note = "On-device text chat"))
        }
        catalogMap.keys.filter { com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it) }.forEach { catalogMap.remove(it) }
        accounts.accounts.filter { it.connected }.forEach { catalogMap[it.providerId] = it.models }
        catalogMap
    }

    suspend fun catalog(providerId: String): List<ModelEntry> =
        catalogs.first()[providerId].orEmpty()

    /** Per-provider auto-refresh freshness and last error, for the Providers screen. */
    val catalogSyncStates: Flow<Map<String, CatalogSyncState>> =
        context.providerStore.data.map { prefs ->
            prefs.asMap().asSequence()
                .filter { it.key.name.startsWith(CATALOG_SYNC_PREFIX) }
                .mapNotNull { (key, value) ->
                    runCatching {
                        json.decodeFromString(CatalogSyncState.serializer(), value as String)
                    }.getOrNull()?.let { key.name.removePrefix(CATALOG_SYNC_PREFIX) to it }
                }.toMap()
        }

    private suspend fun syncState(providerId: String): CatalogSyncState? =
        catalogSyncStates.first()[providerId]

    private suspend fun saveSyncState(providerId: String, state: CatalogSyncState) {
        context.providerStore.edit { prefs ->
            prefs[catalogSyncKey(providerId)] =
                json.encodeToString(CatalogSyncState.serializer(), state)
        }
    }

    /** Raw stored fetched catalog, without custom-model merging. */
    private suspend fun storedCatalog(providerId: String): List<ModelEntry> {
        val prefs = context.providerStore.data.first()
        if (providerId == HarnessProvider.ID) return harnessModels(prefs)
        val raw = prefs[catalogKey(providerId)] ?: return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ModelEntry.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    /**
     * Models that must survive an upstream removal for this provider:
     * its selected model, the active selection, planning/execution,
     * subagent, prompt-improve, and every functional assignment/fallback.
     * Custom models, hidden state, favorites, and pricing overrides live
     * in their own stores and are never touched by a catalog refresh.
     */
    private suspend fun boundModelIds(provider: ProviderConfig): Set<String> {
        val s = settings.settings.first()
        val bound = mutableSetOf(provider.model)
        if (s.activeProviderId == provider.id) s.activeModel?.let { bound += it }
        if (s.planningProviderId == provider.id) s.planningModel?.let { bound += it }
        if (s.executionProviderId == provider.id) s.executionModel?.let { bound += it }
        if (s.subagentProviderId == provider.id) s.subagentModel?.let { bound += it }
        if (s.promptImproveProviderId == provider.id) s.promptImproveModel?.let { bound += it }
        s.functionalModels.models.values.forEach {
            if (it.providerId == provider.id) it.model?.let { model -> bound += model }
        }
        s.functionalModels.fallbacks.values.flatten().forEach {
            if (it.providerId == provider.id) it.model?.let { model -> bound += model }
        }
        return bound.filter { it.isNotBlank() }.toSet()
    }

    /**
     * Refresh every provider whose catalog is stale. Automatic passes
     * respect the auto-refresh toggle, interval, and per-provider
     * backoff; [force] is the manual refresh-all. Local and ChatGPT
     * providers manage their own model lists. Silent, sequential, and
     * a failure keeps that provider's last known catalog.
     */
    suspend fun refreshAllStaleCatalogs(force: Boolean = false): List<Pair<String, String>> {
        val failures = mutableListOf<Pair<String, String>>()
        for (provider in current()) {
            if (com.androidharness.app.local.LocalModelCatalog.isLocal(provider.id)) continue
            if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(provider.id)) continue
            val error = refreshCatalog(provider.id, automatic = !force)
            if (error != null) failures += provider.name to error
        }
        return failures
    }

    suspend fun refreshCatalog(providerId: String, automatic: Boolean = false): String? =
        catalogRefreshLocks.getOrPut(providerId) { Mutex() }.withLock {
            val provider = current().firstOrNull { it.id == providerId } ?: return@withLock "Provider unavailable"
            if (com.androidharness.app.local.LocalModelCatalog.isLocal(providerId)) return@withLock null
            if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(providerId)) return@withLock null
            val connection = provider.copy(name = "", model = "", enabled = true)
            val nowMs = System.currentTimeMillis()
            val priorState = syncState(providerId)
            if (automatic) {
                val appSettings = settings.settings.first()
                if (!appSettings.modelAutoRefreshEnabled) return@withLock null
                if (ModelCatalogSync.inBackoff(priorState, nowMs)) return@withLock null
                if (!ModelCatalogSync.isStale(priorState, nowMs, appSettings.modelAutoRefreshIntervalHours))
                    return@withLock null
            }
            val key = if (providerId == HarnessProvider.ID) harnessApiKey()
                else provider.effectiveApiKey(apiKey(providerId))
            val pool = if (com.androidharness.app.llm.ProviderHeaders.editable(provider)) keys.providerKeyPool(providerId) else null
            if (pool?.keys?.isNotEmpty() == true && pool.keys.none { it.enabled }) {
                val message = "Enable an API key in connection controls."
                saveSyncState(providerId, ModelCatalogSync.onFailure(priorState, nowMs, message, null))
                return@withLock message
            }
            val candidates = pool?.let { com.androidharness.app.llm.RotatingKeyProvider.orderedKeys(providerId, it, provider.baseUrl).map { entry -> entry.value } }.orEmpty().ifEmpty { listOf(key) }
            val result = try {
                var response: ModelCatalog.Result = ModelCatalog.Result.Failed("Provider unavailable")
                for (candidate in candidates) {
                    response = ModelCatalog.listModels(provider, candidate)
                    // Key failover on auth rejection only. A 429 stops the
                    // pass and backs off instead of trying every key.
                    if (response !is ModelCatalog.Result.Failed || response.status !in setOf(401, 402, 403)) break
                }
                response
            }
            catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            }
            when (result) {
                is ModelCatalog.Result.Models -> {
                    if (result.models.isEmpty()) {
                        // An empty listing is a fetch failure, never a
                        // reason to clear the last known catalog.
                        val message = "No model capabilities reported"
                        saveSyncState(providerId, ModelCatalogSync.onFailure(priorState, nowMs, message, null))
                        return@withLock message
                    }
                    val currentConnection = current().firstOrNull { it.id == providerId }?.copy(name = "", model = "", enabled = true)
                    if (currentConnection != connection) return@withLock "Provider connection changed. Try again."
                    saveCatalog(providerId, result.models)
                    saveSyncState(providerId, ModelCatalogSync.onSuccess(priorState, nowMs))
                    null
                }
                is ModelCatalog.Result.Failed -> {
                    saveSyncState(
                        providerId,
                        ModelCatalogSync.onFailure(priorState, nowMs, result.message, result.status),
                    )
                    result.message
                }
            }
        }

    suspend fun detectReasoningLevels(config: ProviderConfig): List<String> {
        fun sameConnection(provider: ProviderConfig?) = provider?.let {
            it.type == config.type && it.baseUrl.trimEnd('/') == config.baseUrl.trimEnd('/') && it.headers == config.headers
        } == true
        check(sameConnection(current().firstOrNull { it.id == config.id })) { "Provider connection changed. Reopen thinking settings." }
        check(!com.androidharness.app.llm.ReasoningDefaults.isLocal(config)) { "This model uses native on/off control." }
        refreshCatalog(config.id)?.let { error(it) } // Explicit check always bypasses the automatic refresh cache.
        check(sameConnection(current().firstOrNull { it.id == config.id })) { "Provider connection changed. Reopen thinking settings." }
        val entry = catalog(config.id).firstOrNull { it.id == config.model }
        check(entry?.reasoningEfforts != null) { "This provider does not report reasoning levels for this model. Keep your levels or edit them manually." }
        val levels = com.androidharness.app.agent.ThinkingSpecs.forProvider(config, entry).reportedLevels
        check(!levels.isNullOrEmpty()) { "No adjustable reasoning levels reported for this model." }
        return levels
    }

    suspend fun customModels(providerId: String): List<ModelEntry> {
        val raw = context.providerStore.data.first()[customModelsKey(providerId)] ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<ModelEntry>>(raw)
        }.getOrDefault(emptyList())
    }

    suspend fun resolveHarnessConfig(config: ProviderConfig): ProviderConfig {
        if (config.id != HarnessProvider.ID) {
            if (!com.androidharness.app.llm.ProviderHeaders.editable(config)) return config
            val headers = keys.providerHeaders(config.id)
            if (headers.any { it.enabled }) {
                val current = current().firstOrNull { it.id == config.id }
                check(current?.baseUrl == config.baseUrl && current.type == config.type) {
                    "This provider connection changed. Choose its model again before resuming."
                }
            }
            return config.copy(headers = headers)
        }
        providers.first() // A background resume can arrive before the UI starts collecting.
        val custom = customModels(HarnessProvider.ID).map { it.id }.toSet()
        return config.copy(model = HarnessProvider.sanitize(config.model, custom))
    }

    suspend fun addCustomModel(providerId: String, modelId: String, reasoning: Boolean? = null) {
        if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(providerId)) return
        if (com.androidharness.app.local.LocalModelCatalog.isLocal(providerId)) return
        val clean = modelId.trim()
        if (clean.isBlank()) return
        context.providerStore.edit { prefs ->
            val key = customModelsKey(providerId)
            val raw = prefs[key]
            val existing = if (raw == null) emptyList() else runCatching {
                json.decodeFromString<List<ModelEntry>>(raw)
            }.getOrDefault(emptyList())
            val updated = listOf(ModelEntry(clean, reasoning = reasoning, custom = true)) +
                existing.filterNot { it.id == clean }
            prefs[key] = json.encodeToString(ListSerializer(ModelEntry.serializer()), updated)
        }
    }

    suspend fun removeCustomModel(providerId: String, modelId: String) {
        context.providerStore.edit { prefs ->
            val key = customModelsKey(providerId)
            val raw = prefs[key]
            val existing = if (raw == null) emptyList() else runCatching {
                json.decodeFromString<List<ModelEntry>>(raw)
            }.getOrDefault(emptyList())
            val updated = existing.filterNot { it.id == modelId }
            if (updated.isEmpty()) prefs.remove(key)
            else prefs[key] = json.encodeToString(ListSerializer(ModelEntry.serializer()), updated)
        }
    }

    /**
     * Store a fetched catalog through the auto-sync merge, so every refresh
     * path adds new models visibly and keeps removed bound models marked
     * unavailable instead of silently deleting them. An empty listing
     * never clears the last known catalog.
     */
    suspend fun saveCatalog(providerId: String, entries: List<ModelEntry>) {
        if (entries.isEmpty()) return
        val provider = current().firstOrNull { it.id == providerId }
        val merged = ModelCatalogSync.merge(
            previous = storedCatalog(providerId),
            fetched = entries,
            boundModelIds = provider?.let { boundModelIds(it) }.orEmpty(),
            nowEpochMs = System.currentTimeMillis(),
        )
        context.providerStore.edit { prefs ->
            prefs[catalogKey(providerId)] =
                json.encodeToString(ListSerializer(ModelEntry.serializer()), merged)
            if (providerId == HarnessProvider.ID) prefs[harnessCatalogSource] = HarnessProvider.CATALOG_SOURCE
        }
        if (providerId == HarnessProvider.ID) HarnessProvider.restoreModels(merged)
    }

    // Old catalog_harness snapshots came from Zen or the hardcoded pool, not Kilo.
    private val harnessCatalogSource = stringPreferencesKey("harness_catalog_source")
    private fun harnessModels(prefs: Preferences): List<ModelEntry> = HarnessProvider.cachedModels(
        prefs[catalogKey(HarnessProvider.ID)], prefs[harnessCatalogSource],
    )

    suspend fun add(name: String, type: ProviderType, baseUrl: String, model: String, apiKey: String,
        headers: List<com.androidharness.app.llm.ProviderHeader> = emptyList()): ProviderConfig =
        add(name, type, baseUrl, model, ProviderKeyPool(apiKey.trim().takeIf { it.isNotEmpty() }?.let {
            listOf(ProviderApiKey(value = it))
        }.orEmpty()), headers)

    suspend fun add(name: String, type: ProviderType, baseUrl: String, model: String, apiKeys: ProviderKeyPool,
        headers: List<com.androidharness.app.llm.ProviderHeader> = emptyList()): ProviderConfig {
        require(apiKeys.error() == null) { apiKeys.error().orEmpty() }
        val config = ProviderConfig(
            id = UUID.randomUUID().toString(),
            name = name,
            type = type,
            baseUrl = baseUrl.ifBlank { type.defaultBaseUrl },
            model = model,
            headers = com.androidharness.app.llm.ProviderHeaders.normalized(headers),
        )
        keys.putProviderHeaders(config.id, config.headers)
        keys.putProviderControls(config.id, apiKeys, com.androidharness.app.llm.ProviderProxy())
        save(current() + config)
        return config
    }

    suspend fun update(config: ProviderConfig, apiKey: String?) = updateConnection(config) {
        if (apiKey != null) keys.putKey(config.id, apiKey)
    }

    suspend fun update(config: ProviderConfig, apiKeys: ProviderKeyPool) {
        require(apiKeys.error() == null) { apiKeys.error().orEmpty() }
        updateConnection(config) { keys.putProviderControls(config.id, apiKeys, keys.providerProxy(config.id)) }
    }

    private suspend fun updateConnection(config: ProviderConfig, saveKeys: () -> Unit) {
        if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(config.id)) return
        if (com.androidharness.app.local.LocalModelCatalog.isLocal(config.id)) return
        if (config.id == HarnessProvider.ID) {
            val custom = customModels(HarnessProvider.ID).map { it.id }.toSet()
            save(current().map { if (it.id == config.id) HarnessProvider.config.copy(model = HarnessProvider.sanitize(config.model, custom)) else it })
            return
        }
        val headers = com.androidharness.app.llm.ProviderHeaders.normalized(config.headers)
        saveKeys()
        keys.putProviderHeaders(config.id, headers)
        save(current().map { if (it.id == config.id) config else it })
    }

    suspend fun controls(config: ProviderConfig): com.androidharness.app.llm.ProviderKeyPool? {
        if (!com.androidharness.app.llm.ProviderHeaders.editable(config)) return null
        val live = current().firstOrNull { it.id == config.id } ?: return null
        check(live.type == config.type && live.baseUrl.trimEnd('/') == config.baseUrl.trimEnd('/')) {
            "Provider connection changed. Choose its model again before continuing."
        }
        return keys.providerKeyPool(config.id)
    }

    suspend fun saveGlobalProxy(proxy: com.androidharness.app.llm.ProviderProxy) {
        keys.putGlobalProviderProxy(proxy)
        context.providerStore.edit { it[headersRevision] = (it[headersRevision] ?: 0L) + 1L }
    }

    suspend fun saveControls(config: ProviderConfig, pool: com.androidharness.app.llm.ProviderKeyPool?, proxy: com.androidharness.app.llm.ProviderProxy) {
        val live = current().firstOrNull { it.id == config.id }
        check(live != null && live.type == config.type && live.baseUrl == config.baseUrl) { "Provider connection changed. Reopen its controls." }
        check(!com.androidharness.app.local.LocalModelCatalog.isLocal(config.id)) { "On-device models do not use provider controls." }
        keys.putProviderControls(config.id, if (com.androidharness.app.llm.ProviderHeaders.editable(config)) pool else null, proxy)
        context.providerStore.edit { it[headersRevision] = (it[headersRevision] ?: 0L) + 1L }
    }

    suspend fun delete(id: String) {
        if (com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(id)) return
        if (com.androidharness.app.local.LocalModelCatalog.isLocal(id)) {
            localModels.remove(id.removePrefix(com.androidharness.app.local.LocalModelCatalog.PROVIDER_PREFIX))
            return
        }
        if (id == HarnessProvider.ID) return
        keys.removeKey(id)
        keys.putProviderHeaders(id, emptyList())
        context.providerStore.edit {
            it.remove(catalogKey(id))
            it.remove(customModelsKey(id))
            it.remove(catalogSyncKey(id))
        }
        ModelVisibility.get(context).remove(id)
        save(current().filterNot { it.id == id })
    }

    fun apiKeys(providerId: String): ProviderKeyPool = keys.providerKeyPool(providerId)

    fun apiKey(providerId: String): String? = when {
        com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(providerId) ->
            if (chatGpt.state.value.accounts.any { it.providerId == providerId && it.connected }) "managed-oauth" else null
        com.androidharness.app.local.LocalModelCatalog.isLocal(providerId) -> "local"
        providerId == HarnessProvider.ID -> HarnessProvider.KEYLESS
        else -> keys.getKey(providerId)
    }

    /**
     * Zen ended anonymous access to its free models (keyless calls get a 403
     * FreeTierError), so the built-in provider rides on the key saved for a
     * provider whose base URL is exactly the opencode.ai HTTPS host. A
     * provider merely named OpenCode is never borrowed from. Falls back to
     * the keyless sentinel.
     */
    suspend fun harnessApiKey(): String = harnessApiKey(current())

    fun harnessApiKey(candidates: List<ProviderConfig>): String =
        keys.getKey(HarnessProvider.ID)?.takeIf { it.isNotBlank() }
            ?: candidates.firstOrNull { it.id != HarnessProvider.ID && HarnessProvider.isOpenCode(it) }
                ?.let { keys.getKey(it.id) }?.takeIf { it.isNotBlank() }
            ?: HarnessProvider.KEYLESS

    /**
     * Learned wire protocol per Harness model. The first chat request for a
     * model probes chat/completions vs /messages; the winner is stored here
     * so every later request routes directly. Keyed by bare model id so the
     * pin survives catalog refetches.
     */
    val harnessWires: Flow<Map<String, String>> = context.providerStore.data.map { prefs ->
        prefs.asMap().asSequence()
            .filter { it.key.name.startsWith(WIRE_PREFIX) }
            .mapNotNull { (key, value) ->
                val model = key.name.removePrefix(WIRE_PREFIX)
                (value as? String)?.takeIf { it.isNotEmpty() }?.let { model to it }
            }
            .toMap()
    }

    suspend fun wire(model: String): String? = harnessWires.first()[model]

    suspend fun pinWire(model: String, wire: String) {
        context.providerStore.edit { it[stringPreferencesKey(WIRE_PREFIX + model)] = wire }
    }

    private fun catalogKey(providerId: String) = stringPreferencesKey(CATALOG_PREFIX + providerId)
    private fun catalogSyncKey(providerId: String) = stringPreferencesKey(CATALOG_SYNC_PREFIX + providerId)
    private fun customModelsKey(providerId: String) = stringPreferencesKey(CUSTOM_MODELS_PREFIX + providerId)

    private suspend fun current(): List<ProviderConfig> = providers.first()

    private suspend fun save(list: List<ProviderConfig>) {
        val raw = json.encodeToString(ListSerializer(ProviderConfig.serializer()), list.filterNot { com.androidharness.app.local.LocalModelCatalog.isLocal(it.id) || com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it.id) })
        context.providerStore.edit {
            it[listKey] = raw
            // Header-only edits leave metadata JSON identical but must refresh collected connections.
            it[headersRevision] = (it[headersRevision] ?: 0L) + 1L
        }
    }

    private companion object {
        const val CATALOG_PREFIX = "catalog_"
        const val CATALOG_SYNC_PREFIX = "catalog_sync_"
        const val CUSTOM_MODELS_PREFIX = "custom_models_"
        const val WIRE_PREFIX = "wire_harness_"
    }
}
