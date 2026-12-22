package com.androidharness.app.tools.mcp

import com.androidharness.app.config.HarnessConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How a workspace decides whether its own servers and plugins may run. */
@Serializable
enum class WorkspaceTrustMode {
    /** Ask before anything new runs, and again when an approved server or plugin changes. */
    ASK_CHANGES,
    /** Ask only for servers and plugins never approved before; edits to approved ones run. */
    ASK_NEW,
    /** Run every server and plugin this workspace defines, now and later, without asking. */
    TRUST_ALL,
    /** Never run this workspace's servers or plugins, and never ask. */
    BLOCK_ALL,
}

enum class TrustItemKind { SERVER, PLUGIN, LANGUAGE_SERVER, PLUGIN_BIN }

/** One thing in a workspace that can run code: approved on its own, by [key], for its exact [hash]. */
data class TrustItem(val key: String, val kind: TrustItemKind, val name: String, val hash: String, val detail: String = "")

/**
 * What the user decided for one workspace. [items] maps an approved item key to
 * the hash it was approved at; [declined] does the same for items the user chose
 * not to run, so they stop asking until that item changes.
 */
@Serializable
data class WorkspaceTrustRecord(
    val mode: WorkspaceTrustMode = WorkspaceTrustMode.ASK_CHANGES,
    val items: Map<String, String> = emptyMap(),
    val declined: Map<String, String> = emptyMap(),
    val updatedAt: Long = 0,
)

enum class TrustItemState { APPROVED, NEW, CHANGED, DECLINED, BLOCKED }

/** A pending item together with why it is asking: new or changed. */
data class TrustPrompt(val item: TrustItem, val state: TrustItemState)

object WorkspaceTrust {
    // Defaults stay out of the hash, so a new optional server field never resets approvals.
    private val json = Json

    fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * Everything in this workspace that can run code, each with a hash of exactly
     * what it runs. Instructions, docs and comments are left out on purpose, so
     * editing them never asks for approval again. A plugin's language servers and
     * bin folders count as part of that plugin.
     */
    fun items(servers: List<McpServerConfig>, config: HarnessConfig): List<TrustItem> {
        val out = mutableListOf<TrustItem>()
        servers.filter { it.enabled }.distinctBy { it.name.lowercase() }.forEach { server ->
            val source = config.serverSources[server.name]
            val plugin = source?.plugin
            // Human name for the Configuration screen; the qualified
            // internal name (episodic_m_ac61_episodic_ac619e) stays the key.
            val displayName = when {
                plugin != null && source.name != plugin -> "${source.name} ($plugin)"
                plugin != null -> plugin
                else -> source?.name ?: server.name
            }
            out += TrustItem("server:${server.name}", TrustItemKind.SERVER, displayName,
                sha256(json.encodeToString(McpServerConfig.serializer(), server) +
                    if (server.pluginRoot.isBlank()) "" else "\n" + server.pluginRoot),
                listOfNotNull(plugin?.let { "Plugin $it" },
                    if (server.isRemote) config.redact(server.url.orEmpty()) else config.redact((listOf(server.command) + server.args).joinToString(" ")),
                ).joinToString(" · "))
        }
        val owned = config.plugins.map { it.name }.toSet()
        config.plugins.forEach { plugin ->
            val lsp = config.languageServers.filter { it.plugin == plugin.name }
            val bins = config.pluginBins.filter(plugin::owns)
            val body = buildString {
                append(plugin.name).append('\n').append(plugin.root).append('\n')
                append(plugin.hooks.sorted().joinToString(",")).append('\n').append(plugin.script).append('\n')
                plugin.commands.forEach { append("${it.event}\u0000${it.type}\u0000${it.matcher}\u0000${it.timeout}\u0000${it.command}\n") }
                lsp.sortedBy { it.name }.forEach { append("lsp ${it.name}\u0000${it.command}\u0000${it.args}\u0000${it.env}\n") }
                bins.sorted().forEach { append("bin $it\n") }
            }
            out += TrustItem("plugin:${plugin.name}", TrustItemKind.PLUGIN, plugin.name, sha256(body),
                listOf(plugin.hooks.sorted().joinToString(", "), lsp.joinToString(", ") { it.name.substringAfter(':') })
                    .filter(String::isNotBlank).joinToString(" · "))
        }
        config.languageServers.filter { it.plugin !in owned }.forEach { lsp ->
            out += TrustItem("lsp:${lsp.name}", TrustItemKind.LANGUAGE_SERVER, lsp.name,
                sha256("${lsp.command}\u0000${lsp.args}\u0000${lsp.env}"), (listOf(lsp.command) + lsp.args).joinToString(" "))
        }
        config.pluginBins.filter { bin -> config.plugins.none { it.owns(bin) } }.forEach { bin ->
            out += TrustItem("bin:$bin", TrustItemKind.PLUGIN_BIN, bin.substringAfterLast('/'), sha256(bin), bin)
        }
        return out
    }

    /**
     * Display grouping for Configuration: a plugin whose only executable
     * surface is its MCP server (no hooks, language servers or bin folder
     * of its own, so its detail is blank) appeared twice, once as the
     * server and once as the plugin, both badged with the same health.
     * Those two rows merge into one; the toggle sets both approvals, so
     * nothing is approved or declined behind the user's back. A plugin
     * with hooks or other surface keeps its own row.
     */
    fun displayGroups(prompts: List<TrustPrompt>): List<List<TrustPrompt>> {
        val mergedPluginKeys = mutableSetOf<String>()
        val groups = mutableListOf<List<TrustPrompt>>()
        for (prompt in prompts) {
            if (prompt.item.key in mergedPluginKeys) continue
            if (prompt.item.kind == TrustItemKind.SERVER) {
                val plugin = prompts.firstOrNull {
                    it.item.kind == TrustItemKind.PLUGIN && it.item.detail.isBlank() &&
                        (prompt.item.detail.startsWith("Plugin ${it.item.name} ·") ||
                            prompt.item.detail == "Plugin ${it.item.name}")
                }
                if (plugin != null) {
                    mergedPluginKeys += plugin.item.key
                    groups += listOf(prompt, plugin)
                    continue
                }
            }
            groups += listOf(prompt)
        }
        return groups
    }

    fun state(item: TrustItem, record: WorkspaceTrustRecord): TrustItemState = when (record.mode) {
        WorkspaceTrustMode.TRUST_ALL -> TrustItemState.APPROVED
        WorkspaceTrustMode.BLOCK_ALL -> TrustItemState.BLOCKED
        WorkspaceTrustMode.ASK_NEW -> when {
            item.key in record.items -> TrustItemState.APPROVED
            item.key in record.declined -> TrustItemState.DECLINED
            else -> TrustItemState.NEW
        }
        WorkspaceTrustMode.ASK_CHANGES -> when {
            record.items[item.key] == item.hash -> TrustItemState.APPROVED
            record.declined[item.key] == item.hash -> TrustItemState.DECLINED
            item.key in record.items || item.key in record.declined -> TrustItemState.CHANGED
            else -> TrustItemState.NEW
        }
    }

    fun approved(item: TrustItem, record: WorkspaceTrustRecord) = state(item, record) == TrustItemState.APPROVED

    /** Items waiting for an answer. Blocking everything never asks. */
    fun pending(items: List<TrustItem>, record: WorkspaceTrustRecord): List<TrustItem> =
        if (record.mode == WorkspaceTrustMode.BLOCK_ALL) emptyList()
        else items.filter { state(it, record) == TrustItemState.NEW || state(it, record) == TrustItemState.CHANGED }

    /** Changes to this fingerprint mean the list a dialog showed is out of date. */
    fun fingerprint(items: List<TrustItem>): String =
        sha256(items.sortedBy { it.key }.joinToString("\n") { "${it.key}\u0000${it.hash}" })

    fun approve(record: WorkspaceTrustRecord, items: List<TrustItem>, now: Long): WorkspaceTrustRecord {
        val approved = items.associate { it.key to it.hash }
        return record.copy(items = record.items + approved, declined = record.declined - approved.keys, updatedAt = now)
    }

    /** Remembers these items as not allowed, so they stop asking until they change. */
    fun decline(record: WorkspaceTrustRecord, items: List<TrustItem>, now: Long): WorkspaceTrustRecord {
        val declined = items.associate { it.key to it.hash }
        return record.copy(items = record.items - declined.keys, declined = record.declined + declined, updatedAt = now)
    }

    /** Forgets every answer about these items, so they ask again. */
    fun forget(record: WorkspaceTrustRecord, keys: Set<String>, now: Long): WorkspaceTrustRecord =
        record.copy(items = record.items - keys, declined = record.declined - keys, updatedAt = now)

    /**
     * The configuration a run may use: only approved servers, plugins, language
     * servers and bin folders. Instructions, skills and permissions stay as they are.
     */
    fun restrict(config: HarnessConfig, approvedKeys: Set<String>): HarnessConfig {
        val plugins = config.plugins.filter { "plugin:${it.name}" in approvedKeys }
        val pluginNames = plugins.map { it.name }.toSet()
        val allPluginNames = config.plugins.map { it.name }.toSet()
        return config.copy(
            servers = config.servers.filter { "server:${it.name}" in approvedKeys },
            plugins = plugins,
            languageServers = config.languageServers.filter {
                if (it.plugin in allPluginNames) it.plugin in pluginNames else "lsp:${it.name}" in approvedKeys
            },
            pluginBins = config.pluginBins.filter { bin ->
                val owner = config.plugins.firstOrNull { it.owns(bin) }
                if (owner != null) owner.name in pluginNames else "bin:$bin" in approvedKeys
            },
        )
    }
}
