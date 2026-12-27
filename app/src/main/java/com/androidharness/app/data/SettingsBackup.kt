package com.androidharness.app.data

import android.net.Uri
import android.provider.DocumentsContract
import com.androidharness.app.AppContainer
import com.androidharness.app.llm.HarnessProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.local.LocalModelCatalog
import com.androidharness.app.tools.mcp.McpServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
data class SettingsBackupFile(
    val version: Int = VERSION,
    val settings: AppSettings,
    val providers: List<BackupProvider> = emptyList(),
    val servers: List<McpServerConfig> = emptyList(),
    val searchKeys: Map<String, String> = emptyMap(),
    /** Every saved search key with its rotation switch; [searchKeys] keeps the first one for older readers. */
    val searchKeyPools: Map<String, com.androidharness.app.llm.ProviderKeyPool> = emptyMap(),
    val groqKey: String? = null,
    val memories: List<BackupMemory> = emptyList(),
    val providerProxy: com.androidharness.app.llm.ProviderProxy = com.androidharness.app.llm.ProviderProxy(),
) {
    companion object {
        /** v4 includes encrypted key pools and provider proxy controls. */
        const val VERSION = 4
    }
}

@Serializable
class BackupProvider(val config: ProviderConfig, val customModels: List<String> = emptyList(), val apiKey: String? = null,
    val headers: List<com.androidharness.app.llm.ProviderHeader> = emptyList(),
    val keyPool: com.androidharness.app.llm.ProviderKeyPool? = null,
    val proxy: com.androidharness.app.llm.ProviderProxy = com.androidharness.app.llm.ProviderProxy())

/** Local models and device sign-ins are not portable API connections. */
object SettingsBackupPolicy {
    private val restoredSuffix = Regex("""^(.*\S)\s+\(restored(?:\s+\d+)?\)$""")

    private fun normalizedProviderName(name: String): String = name.trim().lowercase(java.util.Locale.ROOT)

    /** The display name without one generated restore suffix, or null when there is none. */
    fun withoutRestoredSuffix(name: String): String? =
        restoredSuffix.matchEntire(name.trim())?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Name for a provider being restored. The original name is kept whenever it is free,
     * including when an older restore already added the suffix. The suffix is only a
     * collision marker, numbered when that marker is taken too.
     */
    fun restoredProviderName(originalName: String, existingNames: Collection<String>): String {
        val base = withoutRestoredSuffix(originalName) ?: originalName.trim()
        val taken = existingNames.mapTo(mutableSetOf(), ::normalizedProviderName)
        if (normalizedProviderName(base) !in taken) return base
        var candidate = "$base (restored)"
        var suffix = 2
        while (normalizedProviderName(candidate) in taken) {
            candidate = "$base (restored ${suffix++})"
        }
        return candidate
    }

    /**
     * Existing providers that can drop a generated restore suffix without colliding.
     * Returns provider id to new display name; ids and every other field stay untouched.
     */
    fun restoredSuffixRenames(providers: List<ProviderConfig>): Map<String, String> {
        val taken = providers.mapTo(mutableSetOf()) { normalizedProviderName(it.name) }
        val renames = linkedMapOf<String, String>()
        providers.forEach { provider ->
            if (provider.id == HarnessProvider.ID || isLocal(provider) ||
                com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(provider.id)) return@forEach
            val base = withoutRestoredSuffix(provider.name) ?: return@forEach
            if (normalizedProviderName(base) in taken) return@forEach
            renames[provider.id] = base
            taken += normalizedProviderName(base)
        }
        return renames
    }

    private fun isLocal(config: ProviderConfig): Boolean =
        LocalModelCatalog.isLocal(config.id) || config.baseUrl.startsWith("local://")

    private val secretArgName = Regex("(?i)(api[_-]?key|access[_-]?token|auth|bearer|credential|password|secret|token)")

    /** Drops credential-looking MCP CLI args (flag plus value, or name=value) for plaintext backups. */
    fun scrubMcpArgs(args: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            val name = arg.trimStart('-').substringBefore('=')
            when {
                secretArgName.containsMatchIn(name) && '=' in arg -> i++
                secretArgName.containsMatchIn(name) && arg.startsWith("-") -> i += 2
                else -> { out += arg; i++ }
            }
        }
        return out
    }

    /** Strips userinfo and credential-looking query params from an MCP endpoint URL. */
    fun scrubUrlCredentials(url: String): String = runCatching {
        val uri = java.net.URI(url)
        val query = uri.rawQuery?.split('&')?.filterNot { secretArgName.containsMatchIn(it.substringBefore('=')) }
            ?.joinToString("&")?.takeIf { it.isNotEmpty() }
        java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString() +
            (query?.let { "?$it" } ?: "")
    }.getOrDefault(url.substringBefore('?'))

    fun canExport(config: ProviderConfig): Boolean =
        !isLocal(config) && !com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(config.id)

    /**
     * Drops functional-model provider ids that [keep] rejects, so an export
     * never points at a provider the backup does not carry. The AUDIO
     * function's providerId is a voice preset id, not a provider, and is
     * always kept. Fallback entries without a surviving providerId are
     * dropped; a primary override keeps its other fields and inherits the
     * provider instead.
     */
    fun scrubFunctionalModels(config: FunctionalModelsConfig, keep: (String) -> Boolean): FunctionalModelsConfig =
        FunctionalModelsConfig(
            models = config.models.mapValues { (key, entry) ->
                if (key == FunctionalFunction.AUDIO.key) entry
                else entry.copy(providerId = entry.providerId?.takeIf(keep))
            },
            fallbacks = config.fallbacks.mapValues { (key, entries) ->
                if (key == FunctionalFunction.AUDIO.key) entries
                else entries.mapNotNull { entry ->
                    entry.providerId?.takeIf(keep)?.let { entry.copy(providerId = it) }
                }
            }.filterValues { it.isNotEmpty() },
        )

    /**
     * Rewrites functional-model provider ids through a restore's old-to-new
     * provider id map. Unmapped ids drop to inherit (fallbacks drop the
     * entry); AUDIO voice preset ids pass through unchanged.
     */
    fun remapFunctionalModels(config: FunctionalModelsConfig, ids: Map<String, String>): FunctionalModelsConfig =
        FunctionalModelsConfig(
            models = config.models.mapValues { (key, entry) ->
                if (key == FunctionalFunction.AUDIO.key) entry
                else entry.copy(providerId = entry.providerId?.let(ids::get))
            },
            fallbacks = config.fallbacks.mapValues { (key, entries) ->
                if (key == FunctionalFunction.AUDIO.key) entries
                else entries.mapNotNull { entry ->
                    entry.providerId?.let(ids::get)?.let { entry.copy(providerId = it) }
                }
            }.filterValues { it.isNotEmpty() },
        )

    private fun filterSelections(settings: AppSettings, keep: (String) -> Boolean): AppSettings {
        val active = settings.activeProviderId?.let(keep) == true
        val planning = settings.planningProviderId?.let(keep) == true
        val execution = settings.executionProviderId?.let(keep) == true
        val subagent = settings.subagentProviderId?.let(keep) == true
        val assistant = settings.assistantProviderId?.let(keep) == true
        val promptImprove = settings.promptImproveProviderId?.let(keep) == true
        return settings.copy(
            chatAgents = settings.chatAgents.map { it.copy(model = it.model?.takeIf { choice -> keep(choice.providerId) }) },
            activeProviderId = settings.activeProviderId.takeIf { active },
            activeModel = settings.activeModel.takeIf { active },
            planningProviderId = settings.planningProviderId.takeIf { planning },
            planningModel = settings.planningModel.takeIf { planning },
            executionProviderId = settings.executionProviderId.takeIf { execution },
            executionModel = settings.executionModel.takeIf { execution },
            subagentProviderId = settings.subagentProviderId.takeIf { subagent },
            subagentModel = settings.subagentModel.takeIf { subagent },
            assistantProviderId = settings.assistantProviderId.takeIf { assistant },
            assistantModel = settings.assistantModel.takeIf { assistant },
            promptImproveProviderId = settings.promptImproveProviderId.takeIf { promptImprove },
            promptImproveModel = settings.promptImproveModel.takeIf { promptImprove },
            functionalModels = scrubFunctionalModels(settings.functionalModels, keep),
            providerOrder = settings.providerOrder.filter(keep),
            disabledProviderIds = settings.disabledProviderIds.filter(keep).toSet(),
            fallbackPolicy = settings.fallbackPolicy.copy(targets = settings.fallbackPolicy.targets.filter { keep(it.providerId) }),
        )
    }

    fun exportSettings(settings: AppSettings, providerIds: Set<String>): AppSettings =
        filterSelections(settings) { id ->
            id in providerIds && !LocalModelCatalog.isLocal(id) &&
                !com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(id)
        }.copy(
            pinnedSessions = emptySet(), archivedSessions = emptySet(), lastActiveSessionId = null,
            lastConversationKind = ConversationKind.CODE,
            permissionMode = com.androidharness.app.agent.PermissionMode.CONFIRM_RISKY,
            biometricLockEnabled = false, biometricLockTimeoutMinutes = 0, allowScreenshots = false,
            localModelExperimental = false, liveMode = LiveModeSettings(),
        )

    /** Older v1 files can contain local references; ignore them before preview and restore. */
    fun withoutLocalModels(file: SettingsBackupFile): SettingsBackupFile {
        val removedIds = file.providers.filter { isLocal(it.config) }.map { it.config.id }.toSet()
        return file.copy(
            settings = filterSelections(file.settings) { !LocalModelCatalog.isLocal(it) && it !in removedIds }
                .copy(localModelExperimental = false),
            providers = file.providers.filterNot { isLocal(it.config) },
        )
    }
}

/** Never show raw exceptions: provider URLs and file-provider errors may contain secrets. */
fun settingsBackupExportError(error: Exception): String = when (error) {
    // Size errors carry only byte counts, never settings content, so the
    // actual size and limit can be shown instead of a generic hint.
    is BackupArchiveCap.ExceededException -> "Export failed. Backup too large: at least ${error.actualBytes} bytes when stopped, over the 100 MB limit (${error.maxBytes} bytes). Partial backup deleted."
    is BackupEncryption.TooLargeException -> "Export failed. Backup is too large: ${error.actualBytes} bytes, over the settings-backup limit (${error.maxBytes} bytes)."
    is SettingsBackupValidationException -> "Export failed. ${error.problem.hint}"
    is SettingsBackupCredentialsException -> "Export failed. Saved credentials could not be read. Check your API connections and search or voice keys."
    is SecurityException -> "Export failed. Choose a destination you can write to."
    is java.io.IOException -> "Export failed. Check the destination and available space, then retry. No incomplete backup was kept."
    is java.security.GeneralSecurityException -> "Export failed. Password encryption is unavailable on this device."
    is IllegalArgumentException -> "Export failed. Check provider connections, model settings and password length."
    else -> "Export failed. Check your settings and try again."
}

enum class SettingsBackupProblem(val hint: String) {
    VERSION("This settings backup version is unsupported."),
    CONNECTION_COUNT("The backup supports up to 100 API providers and 100 MCP servers."),
    SKILLS("Some disabled skill names are too long or there are too many. Review Skills settings."),
    MODEL_SELECTION("A selected model ID is too long. Review your model selections."),
    VOICE("A saved voice setting is unsupported. Choose the voice engine and model again in Voice settings."),
    PROVIDERS("A saved provider is invalid or duplicated. Review Manage providers in Models settings."),
    SEARCH("A saved search setting is unsupported. Review Web search settings."),
    MODEL_LIMITS("Saved model limits are outside the backup range. Review Run limits in Agent settings."),
    PROVIDER_REFERENCE("A selected provider is missing. Choose your models again in Models and Subagent settings."),
    PROVIDER_URL("A saved provider URL is invalid. Review Manage providers in Models settings."),
    CUSTOM_MODELS("A custom model ID is empty or too long. Review Manage providers in Models settings."),
    PROVIDER_CONTROLS("An API key pool or proxy setting is invalid. Review connection controls."),
    PROVIDER_HEADERS("A custom provider header is invalid. Review Manage providers in Models settings."),
    MCP("An MCP server name or transport is invalid, or names are duplicated. Review MCP servers settings."),
    CHAT_AGENTS("A saved Chat agent is invalid. Review Chat agents in Settings."),
    MEMORY("A saved memory is invalid or duplicated. Review Memory settings."),
    APPEARANCE("A saved palette or Harness Canvas setting is invalid. Review Appearance settings."),
    SUMMARY("A saved summary setting is outside its range. Review Summary Settings in Agent settings."),
}

class SettingsBackupValidationException(val problem: SettingsBackupProblem) : IllegalArgumentException(problem.hint)
private class SettingsBackupCredentialsException(cause: Exception) : Exception(cause)

object SettingsBackupValidation {
    private fun check(valid: Boolean, problem: SettingsBackupProblem) {
        if (!valid) throw SettingsBackupValidationException(problem)
    }

    fun validate(file: SettingsBackupFile) {
        check(file.version in 1..SettingsBackupFile.VERSION, SettingsBackupProblem.VERSION)
        check(file.providers.size <= 100 && file.servers.size <= 100, SettingsBackupProblem.CONNECTION_COUNT)
        check(file.settings.disabledSkills.size <= 1000 && file.settings.disabledSkills.all { it.length <= 500 }, SettingsBackupProblem.SKILLS)
        check(listOfNotNull(file.settings.activeModel, file.settings.planningModel, file.settings.executionModel).all { it.length <= 500 }, SettingsBackupProblem.MODEL_SELECTION)
        check(file.settings.fallbackPolicy.valid(), SettingsBackupProblem.MODEL_SELECTION)
        // Voice provider ids are user-defined (custom endpoints exist), so these
        // are format checks rather than a fixed allow-list.
        check(file.settings.groqWhisperModel.length <= 200, SettingsBackupProblem.VOICE)
        check(file.settings.ttsGroqModel.length <= 200 && file.settings.ttsGroqVoice.length <= 200, SettingsBackupProblem.VOICE)
        check(file.settings.voiceSelections.size <= 200 &&
            file.settings.voiceSelections.all { (id, sel) ->
                id.length in 1..200 && sel.sttModel.length <= 200 &&
                    sel.ttsModel.length <= 200 && sel.ttsVoice.length <= 200
            }, SettingsBackupProblem.VOICE)
        check(file.providers.map { it.config.id }.distinct().size == file.providers.size, SettingsBackupProblem.PROVIDERS)
        check(file.settings.providerOrder.size <= 100 && file.settings.disabledProviderIds.size <= 100 &&
            (file.settings.providerOrder + file.settings.disabledProviderIds).all { it.length <= 500 }, SettingsBackupProblem.PROVIDERS)
        check(file.searchKeys.keys.all { it in com.androidharness.app.tools.SearchProviders.apiIds }, SettingsBackupProblem.SEARCH)
        check(file.searchKeyPools.all { (name, pool) -> name in com.androidharness.app.tools.SearchProviders.apiIds && pool.error() == null }, SettingsBackupProblem.SEARCH)
        val s = file.settings
        check(s.memoryEntryMaxChars > 0, SettingsBackupProblem.MEMORY)
        check(s.customPalettes.size <= 24 && s.customPalettes.all { it.valid() } && s.customPalettes.map { it.id }.distinct().size == s.customPalettes.size &&
            (s.activeCustomPaletteId == null || s.customPalettes.any { it.id == s.activeCustomPaletteId }), SettingsBackupProblem.APPEARANCE)
        check(s.granularColors.valid(), SettingsBackupProblem.APPEARANCE)
        check(s.harnessCanvas.dim.isFinite() && s.harnessCanvas.dim in 0f..1f &&
            (s.harnessCanvas.imageId == null || canvasImageIdPattern.matches(s.harnessCanvas.imageId)) &&
            (s.harnessCanvas.seed == null || s.harnessCanvas.seed in 0xFF000000..0xFFFFFFFF), SettingsBackupProblem.APPEARANCE)
        check(runCatching { ChatAgentProfile.encodeList(s.chatAgents) }.isSuccess, SettingsBackupProblem.CHAT_AGENTS)
        check((s.autoCompactTokens == 0 || s.autoCompactTokens >= 1_024) && s.maxContextTokens in 8192..2_000_000 && s.maxOutputTokens in 1..1_000_000 && s.maxIterations in 0..10_000, SettingsBackupProblem.MODEL_LIMITS)
        check(s.resumePrompt.length <= com.androidharness.app.agent.RunRecovery.MAX_PROMPT_CHARS, SettingsBackupProblem.MODEL_LIMITS)
        check(s.summaryTokenThreshold.isFinite() &&
            s.summaryTokenThreshold in AppSettings.SUMMARY_TOKEN_THRESHOLD_MIN..AppSettings.SUMMARY_TOKEN_THRESHOLD_MAX &&
            s.summaryMessageCountThreshold in AppSettings.SUMMARY_MESSAGE_COUNT_THRESHOLD_MIN..AppSettings.SUMMARY_MESSAGE_COUNT_THRESHOLD_MAX,
            SettingsBackupProblem.SUMMARY)
        check(s.webSearchProvider in com.androidharness.app.tools.SearchProviders.ids, SettingsBackupProblem.SEARCH)
        check(s.disabledSearchProviders.all { it in com.androidharness.app.tools.SearchProviders.ids }, SettingsBackupProblem.SEARCH)
        check(s.voiceEngine == "inbuilt" || s.voiceEngine.length in 1..200, SettingsBackupProblem.VOICE)
        check(s.ttsEngine == "system" || s.ttsEngine.length in 1..200, SettingsBackupProblem.VOICE)
        val ids = file.providers.map { it.config.id }.toSet() + HarnessProvider.ID
        check(listOfNotNull(s.activeProviderId, s.planningProviderId, s.executionProviderId, s.subagentProviderId, s.assistantProviderId).all { it in ids }, SettingsBackupProblem.PROVIDER_REFERENCE)
        check(file.providerProxy.error() == null, SettingsBackupProblem.PROVIDER_CONTROLS)
        file.providers.forEach {
            check(it.keyPool?.error() == null && it.proxy.error() == null, SettingsBackupProblem.PROVIDER_CONTROLS)
            check(com.androidharness.app.llm.ProviderHeaders.error(it.headers) == null, SettingsBackupProblem.PROVIDER_HEADERS)
            check(!com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it.config.id), SettingsBackupProblem.PROVIDERS)
            check(it.config.id.isNotBlank() && it.config.name.length in 1..200 && it.customModels.size <= 1000, SettingsBackupProblem.PROVIDERS)
            check(!LocalModelCatalog.isLocal(it.config.id), SettingsBackupProblem.PROVIDERS)
            // Use the same URL parser as API requests. java.net.URI rejects valid
            // HTTP endpoints with Unicode or underscore hostnames, for example.
            val url = it.config.baseUrl.toHttpUrlOrNull()
            val uri = runCatching { java.net.URI(it.config.baseUrl) }.getOrNull()
            check(url != null && uri != null && uri.scheme.lowercase() in setOf("http", "https") &&
                !uri.rawAuthority.isNullOrBlank() && uri.rawUserInfo == null &&
                url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty(), SettingsBackupProblem.PROVIDER_URL)
            check(it.customModels.all { model -> model.length in 1..500 }, SettingsBackupProblem.CUSTOM_MODELS)
        }
        check(file.servers.map { it.name }.distinct().size == file.servers.size, SettingsBackupProblem.MCP)
        file.servers.forEach { check(it.name.length in 1..200 && it.type in setOf("stdio", "http", "sse"), SettingsBackupProblem.MCP) }
        check(file.memories.size <= 1000, SettingsBackupProblem.MEMORY)
        check(file.memories.map { it.id }.distinct().size == file.memories.size, SettingsBackupProblem.MEMORY)
        val scopes = MemoryScope.entries.mapTo(mutableSetOf()) { it.name }
        val categories = MemoryCategory.entries.mapTo(mutableSetOf()) { it.name }
        file.memories.forEach { memory ->
            check(memory.id.isNotBlank() && memory.id.length <= 200, SettingsBackupProblem.MEMORY)
            // A user may have reduced the entry limit since saving this memory.
            check(memory.text.isNotBlank(), SettingsBackupProblem.MEMORY)
            check(memory.category in categories && memory.scope in scopes && memory.section in MemorySection.entries.map { it.name }, SettingsBackupProblem.MEMORY)
            check((memory.consolidatedInto?.length ?: 0) <= 200 && memory.consolidatedInto != memory.id, SettingsBackupProblem.MEMORY)
            check(memory.scope != MemoryScope.PROJECT.name || !memory.projectId.isNullOrBlank(), SettingsBackupProblem.MEMORY)
            check((memory.projectId?.length ?: 0) <= 500 && (memory.sourceSessionId?.length ?: 0) <= 200, SettingsBackupProblem.MEMORY)
            check(memory.agentId == null || memory.agentId.length in 1..100 && memory.section == "CHAT", SettingsBackupProblem.MEMORY)
            check(memory.useCount >= 0, SettingsBackupProblem.MEMORY)
            check((memory.folder?.length ?: 0) <= 200 && memory.keywords.length <= 2_000 && memory.folderAgents.length <= 5_000, SettingsBackupProblem.MEMORY)
        }
    }
}

/** Backups written before codeStart existed carry only the legacy Code resume toggle. */
internal fun legacyCodeStart(file: SettingsBackupFile, text: String): SettingsBackupFile {
    val hasCodeStart = runCatching {
        Json { encodeDefaults = true }.parseToJsonElement(text).jsonObject["settings"]?.jsonObject?.containsKey("codeStart") == true
    }.getOrDefault(true)
    if (hasCodeStart) return file
    val derived = if (file.settings.resumeLastChat) CodeStartMode.LAST_CODE else CodeStartMode.NEW_CODE
    return file.copy(settings = file.settings.copy(codeStart = derived))
}

/**
 * Settings, provider, MCP server and memory backup.
 *
 * When [buildFile] is called with `includeKeys = true` the result contains
 * live credentials. Callers must only ever write that form into a
 * password-encrypted archive; enforcing encryption is the caller's job and
 * this class cannot check it. The `includeKeys = false` form carries no
 * provider keys, key pools, search or voice keys, provider headers or proxy
 * credentials, and MCP servers are scrubbed of env and headers.
 */
class SettingsBackup(private val c: AppContainer) {
    companion object {
        // ignoreUnknownKeys plus a default on every AppSettings field is
        // what lets an original AndroidHarness settings backup decode here:
        // AH2-only fields (granularColors, thinkingOrb,
        // metaCacheRetention24h, memoryTailCapChars, worldBookEnabled,
        // functionalModels, ...) fall back to their defaults and upstream
        // fields this build does not know are skipped.
        private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

        fun encodeFile(file: SettingsBackupFile): String =
            json.encodeToString(SettingsBackupFile.serializer(), file)

        /** Parses, migrates and validates backup text; the inverse of [encodeFile]. */
        fun decodeText(text: String): SettingsBackupFile {
            val decoded = json.decodeFromString(SettingsBackupFile.serializer(), text)
            // An old backup without the ratio field decodes to the default;
            // that default is not a saved ratio and must not cap the legacy
            // value, so presence is read from the text itself.
            val savedRatioPresent = runCatching {
                Json { encodeDefaults = true }.parseToJsonElement(text).jsonObject["settings"]
                    ?.jsonObject?.containsKey("summaryTokenThreshold") == true
            }.getOrDefault(true)
            return legacyCodeStart(decoded, text)
                .let(SettingsBackupPolicy::withoutLocalModels)
                .also(SettingsBackupValidation::validate)
                .let { migrateLegacyAutoCompact(it, savedRatioPresent) }
        }

        /**
         * A backup can carry both a saved summary ratio and a legacy
         * absolute auto-compact value. The smaller trigger wins and the
         * legacy value is dropped, so preview and restore agree and the
         * migrated ratio is what gets persisted.
         */
        internal fun migrateLegacyAutoCompact(
            file: SettingsBackupFile,
            savedRatioPresent: Boolean = true,
        ): SettingsBackupFile {
            val s = file.settings
            if (s.autoCompactTokens <= 0) return file
            val ratio = com.androidharness.app.agent.AutoCompaction.effectiveRatio(
                s.summaryTokenThreshold.takeIf { savedRatioPresent },
                s.autoCompactTokens, s.maxContextTokens)
                ?: return file
            return file.copy(settings = s.copy(
                summaryTokenThreshold = AppSettings.sanitizeSummaryTokenThreshold(ratio),
                autoCompactTokens = 0))
        }
    }

    private fun <T> credential(read: () -> T?): T? = try { read() }
        catch (e: Exception) { throw SettingsBackupCredentialsException(e) }

    /**
     * Builds and validates the backup payload without writing it anywhere.
     * MCP servers are always listed, always disabled, and scrubbed of env
     * and headers when [includeKeys] is false.
     */
    suspend fun buildFile(includeKeys: Boolean): SettingsBackupFile = withContext(Dispatchers.IO) {
        val current = c.settings.settings.first()
        val configs = c.providers.providers.first().distinctBy { it.id }.filter(SettingsBackupPolicy::canExport)
        val s = SettingsBackupPolicy.exportSettings(current, configs.map { it.id }.toSet() + HarnessProvider.ID)
        val providers = configs.map { config ->
            BackupProvider(config, c.providers.customModels(config.id).map { it.id },
                if (includeKeys && config.id != HarnessProvider.ID) credential { c.keys.getKey(config.id) } else null,
                if (includeKeys) config.headers else emptyList(),
                if (com.androidharness.app.llm.ProviderHeaders.editable(config)) c.keys.providerKeyPool(config.id).let { pool ->
                    if (includeKeys) pool else pool.copy(keys = emptyList())
                } else null,
                c.keys.providerProxy(config.id).let { if (includeKeys) it else it.withoutCredentials() })
        }
        val file = SettingsBackupFile(settings = s, providers = providers,
            servers = c.mcp.servers.value.map { server ->
                if (includeKeys) server.copy(enabled = false)
                else server.copy(enabled = false, env = emptyMap(), headers = emptyMap(),
                    args = SettingsBackupPolicy.scrubMcpArgs(server.args),
                    url = server.url?.let { SettingsBackupPolicy.scrubUrlCredentials(it) })
            },
            searchKeys = if (includeKeys) com.androidharness.app.tools.SearchProviders.apiIds.mapNotNull { name -> credential { c.keys.searchApiKey(name) }?.let { name to it } }.toMap() else emptyMap(),
            searchKeyPools = if (includeKeys) com.androidharness.app.tools.SearchProviders.apiIds.mapNotNull { name ->
                credential { c.keys.searchKeyPool(name) }?.takeIf { it.keys.isNotEmpty() }?.let { name to it }
            }.toMap() else emptyMap(),
            groqKey = if (includeKeys) credential { c.keys.groqApiKey() } else null,
            memories = c.memory.backup(),
            providerProxy = c.keys.providerProxy(null).let { if (includeKeys) it else it.withoutCredentials() })
        SettingsBackupValidation.validate(file)
        file
    }

    fun encodeFile(file: SettingsBackupFile): String = Companion.encodeFile(file)

    /** Parses, migrates and validates backup text; the inverse of [encodeFile]. */
    fun decodeText(text: String): SettingsBackupFile = Companion.decodeText(text)

    suspend fun exportTo(uri: Uri, password: CharArray, includeKeys: Boolean) = withContext(Dispatchers.IO) {
        try {
            val file = buildFile(includeKeys)
            val plain = encodeFile(file).toByteArray(Charsets.UTF_8)
            val encrypted = try { BackupEncryption.encrypt(plain, password) } finally { plain.fill(0) }
            // BackupEncryption already caps this at 4 MB; check the final
            // encrypted size against the 100 MB cap before opening the
            // destination, and count the bytes as they are written.
            BackupArchiveCap.requireWithinCap(encrypted.size.toLong())
            val raw = c.appContext.contentResolver.openOutputStream(uri, "wt")
                ?: throw java.io.IOException("Cannot open backup destination.")
            try {
                raw.use { BackupArchiveCap.CountingOutputStream(it).write(encrypted) }
            } catch (e: Throwable) {
                // Delete only after successful open truncated destination;
                // pre-open failure must preserve any prior backup there.
                runCatching { c.appContext.contentResolver.delete(uri, null, null) }
                runCatching { DocumentsContract.deleteDocument(c.appContext.contentResolver, uri) }
                throw e
            }
        } finally { password.fill('\u0000') }
    }

    suspend fun read(uri: Uri, password: CharArray): SettingsBackupFile = withContext(Dispatchers.IO) {
        try {
            val bytes = c.appContext.contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > BackupEncryption.MAX_BYTES) throw BackupEncryption.TooLargeException((out.size() + n).toLong())
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            } ?: error("Cannot open backup.")
            val plain = BackupEncryption.decrypt(bytes, password)
            try {
                decodeText(plain.toString(Charsets.UTF_8))
            } finally { plain.fill(0) }
        } finally { password.fill('\u0000') }
    }

    /**
     * Restores [backup]. [MassImportMode.MERGE] and
     * [MassImportMode.SKIP_DUPLICATES] keep the historical behavior:
     * providers and MCP servers are added beside what exists (with a
     * "(restored)" name on collision) and saved keys are only filled in
     * where none exist. [MassImportMode.REPLACE] first deletes every
     * existing exportable provider (never the built-in Harness provider,
     * local models or the ChatGPT sign-in, which backups never carry) and
     * removes every existing MCP server, then runs the same merge logic, so
     * the result is exactly the backup's providers and servers. All MCP
     * servers are removed rather than only those missing from the backup
     * because the import always adds servers under a new name; keeping the
     * ones in the backup would duplicate them. Search and voice keys are
     * still only filled where missing, in every mode.
     */
    suspend fun restore(backup: SettingsBackupFile, mode: MassImportMode = MassImportMode.MERGE) = withContext(Dispatchers.IO) {
        val file = SettingsBackupPolicy.withoutLocalModels(backup)
        SettingsBackupValidation.validate(file)
        require(c.runManager.runningSessionIds.value.isEmpty()) { "Stop running tasks before restoring settings." }
        if (mode == MassImportMode.REPLACE) {
            c.providers.providers.first()
                .filter { it.id != HarnessProvider.ID && SettingsBackupPolicy.canExport(it) }
                .forEach { c.providers.delete(it.id) }
            c.mcp.servers.value.forEach { c.mcp.removeServer(it.name) }
        }
        val ids = mutableMapOf(HarnessProvider.ID to HarnessProvider.ID)
        val takenNames = c.providers.providers.first().mapTo(mutableListOf()) { it.name }
        file.providers.filterNot { it.config.id == HarnessProvider.ID }.forEach { entry ->
            val p = entry.config
            val restoredName = SettingsBackupPolicy.restoredProviderName(p.name, takenNames)
            takenNames += restoredName
            val restored = c.providers.add(restoredName, p.type, p.baseUrl, p.model, entry.apiKey.orEmpty(), entry.headers)
            ids[p.id] = restored.id
            c.providers.saveControls(restored, entry.keyPool, entry.proxy)
            entry.customModels.forEach { c.providers.addCustomModel(restored.id, it) }
        }
        file.providers.firstOrNull { it.config.id == HarnessProvider.ID }?.customModels?.forEach {
            c.providers.addCustomModel(HarnessProvider.ID, it)
        }
        if (file.version >= 4) c.providers.saveGlobalProxy(file.providerProxy)
        file.providers.firstOrNull { it.config.id == HarnessProvider.ID }?.let { entry ->
            c.keys.putProviderControls(HarnessProvider.ID, null, entry.proxy)
        }
        if (file.servers.isNotEmpty()) c.mcp.importDisabledServers(file.servers)
        file.searchKeyPools.forEach { (name, pool) -> if (c.keys.searchApiKey(name) == null) c.keys.putSearchKeyPool(name, pool) }
        file.searchKeys.forEach { (name, key) -> if (c.keys.searchApiKey(name) == null) c.keys.putSearchApiKey(name, key) }
        file.groqKey?.let {
            if (c.keys.groqApiKey() == null) c.keys.putGroqApiKey(it)
            // Restored keys must also reach the provider slot the voice screen reads.
            if (c.keys.voiceApiKey(com.androidharness.app.data.audio.VoicePresets.GROQ) == null) {
                c.keys.putVoiceApiKey(com.androidharness.app.data.audio.VoicePresets.GROQ, it)
            }
        }
        val s = file.settings
        c.settings.restorePortable(s.copy(chatAgents = s.chatAgents.map { agent -> agent.copy(model = agent.model?.let { choice -> ids[choice.providerId]?.let { choice.copy(providerId = it) } }) },
            activeProviderId = ids[s.activeProviderId],
            planningProviderId = ids[s.planningProviderId], executionProviderId = ids[s.executionProviderId],
            subagentProviderId = ids[s.subagentProviderId],
            assistantProviderId = ids[s.assistantProviderId],
            promptImproveProviderId = ids[s.promptImproveProviderId],
            promptImproveModel = s.promptImproveModel.takeIf { ids[s.promptImproveProviderId] != null },
            functionalModels = SettingsBackupPolicy.remapFunctionalModels(s.functionalModels, ids),
            providerOrder = s.providerOrder.mapNotNull(ids::get),
            disabledProviderIds = s.disabledProviderIds.mapNotNull(ids::get).toSet(),
            fallbackPolicy = s.fallbackPolicy.copy(targets = s.fallbackPolicy.targets.mapNotNull { target ->
                ids[target.providerId]?.let { target.copy(providerId = it) }
            })))
        // Memories merge instead of replacing. A project that is not on this
        // device is kept as a global memory rather than dropped.
        val availableProjects = c.workspace.projects.first().map { it.id }.toSet()
        c.memory.importMissing(file.memories) { id -> id?.takeIf { it in availableProjects } }
    }
}
