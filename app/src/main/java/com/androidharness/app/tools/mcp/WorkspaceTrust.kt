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
     * what it runs. Workspace instructions, docs and comments are left out on
     * purpose, so editing them never asks for approval again; a plugin's own
     * skills, agents and instructions are in its hash, because approving the
     * plugin is what lets them reach the model. A plugin's language servers and
     * bin folders count as part of that plugin.
     */
    fun items(
        servers: List<McpServerConfig>,
        config: HarnessConfig,
        workspaceRoot: java.io.File? = null,
    ): List<TrustItem> {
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
            val serverBases = listOfNotNull(
                server.pluginRoot.takeIf { it.isNotBlank() }?.let { java.io.File(it) },
                source?.root?.takeIf { it.isNotBlank() }?.let { java.io.File(it) },
                workspaceRoot,
            )
            out += TrustItem("server:${server.name}", TrustItemKind.SERVER, displayName,
                sha256(json.encodeToString(McpServerConfig.serializer(), server) +
                    (if (server.pluginRoot.isBlank()) "" else "\n" + server.pluginRoot) +
                    codeFilesDigest(listOf(server.command) + server.args, serverBases)),
                listOfNotNull(plugin?.let { "Plugin $it" },
                    if (server.isRemote) config.redact(server.url.orEmpty()) else config.redact((listOf(server.command) + server.args).joinToString(" ")),
                ).joinToString(" · "))
        }
        // Every loaded plugin gets an item, including skills/agents-only
        // ones that create no ConfigPlugin: their skills carry support
        // scripts and their instructions enter the prompt, so declining
        // (or never approving) the plugin must be able to strip them.
        val pluginNames = (config.plugins.map { it.name } + config.pluginSummaries.map { it.name }).distinct()
        val owned = pluginNames.toSet()
        pluginNames.forEach { name ->
            val plugin = config.plugins.firstOrNull { it.name == name }
            val summary = config.pluginSummaries.firstOrNull { it.name == name }
            val lsp = config.languageServers.filter { it.plugin == name }
            val bins = if (plugin == null) emptyList() else config.pluginBins.filter(plugin::owns)
            val skills = config.skills.filter { (key, skill) -> skill.plugin == name || key.startsWith("$name:") }
            val agents = config.agents.filterKeys { it.startsWith("$name:") }
            val instructions = config.instructions.filter { it.plugin == name }
            val body = buildString {
                append(name).append('\n').append(plugin?.root.orEmpty()).append('\n')
                append(plugin?.hooks.orEmpty().sorted().joinToString(",")).append('\n')
                append(plugin?.script.orEmpty()).append('\n')
                plugin?.commands.orEmpty().forEach {
                    append("${it.event}\u0000${it.type}\u0000${it.matcher}\u0000${it.timeout}\u0000${it.source}\u0000${it.command}\n")
                }
                // Options reach hooks as env vars and ${'$'}{user_config.*} expansions.
                plugin?.options.orEmpty().entries.sortedBy { it.key }.forEach { append("option ${it.key}\u0000${it.value}\n") }
                lsp.sortedBy { it.name }.forEach {
                    append("lsp ${it.name}\u0000${it.command}\u0000${it.args}\u0000${it.env}\u0000")
                    append(it.extensions.entries.sortedBy { e -> e.key }).append('\u0000')
                    append(it.initializationOptions?.toString().orEmpty()).append('\n')
                }
                bins.sorted().forEach { append("bin $it\n") }
                summary?.let {
                    append("summary\u0000${it.description}\u0000${it.version}\u0000${it.skills}\u0000${it.agents}")
                    append("\u0000${it.servers}\u0000${it.commands}\u0000${it.languageServers}\u0000${it.hooks}\u0000${it.instructions}\n")
                }
                skills.entries.sortedBy { it.key }.forEach { (key, skill) ->
                    append("skill $key\u0000${sha256(skill.content)}")
                    skill.files.entries.sortedBy { it.key }.forEach { f -> append("\u0000${f.key}:${sha256(f.value)}") }
                    // Folder skills read support files on demand, so they are
                    // not in [files]; digest the folder (bounded) instead.
                    skill.directory?.let { dir ->
                        val folder = java.io.File(dir)
                        if (folder.isDirectory) append("\u0000dir:" + directoryDigest(folder))
                    }
                    append('\n')
                }
                agents.entries.sortedBy { it.key }.forEach { (key, agent) ->
                    append("agent $key\u0000${agent.description}\u0000${agent.model}\u0000${agent.allowed}\u0000${agent.tools}")
                    agent.instructions.forEach { append("\u0000${it.path}:${sha256(it.text)}") }
                    append('\n')
                }
                instructions.forEach { append("instructions ${it.path}\u0000${sha256(it.text)}\n") }
                config.references.filter { it.plugin == name }
                    .forEach { append("reference ${it.path}\n") }
            }
            val pluginBases = listOfNotNull(
                plugin?.root?.takeIf { it.isNotBlank() }?.let { java.io.File(it) },
                workspaceRoot,
            )
            val pluginDigest = codeFilesDigest(
                plugin?.commands.orEmpty().flatMap { tokens(it.command) } +
                    lsp.flatMap { listOf(it.command) + it.args },
                pluginBases,
            ) + bins.sorted().joinToString("") { bin ->
                val dir = java.io.File(bin)
                if (dir.isDirectory) "\nbindir:$bin:" + directoryDigest(dir) else ""
            }
            val detail = listOfNotNull(
                plugin?.hooks?.sorted()?.joinToString(", ")?.takeIf(String::isNotBlank),
                lsp.joinToString(", ") { it.name.substringAfter(':') }.takeIf(String::isNotBlank),
                skills.keys.sorted().joinToString(", ").takeIf(String::isNotBlank)?.let { "skills: $it" },
                agents.keys.sorted().joinToString(", ").takeIf(String::isNotBlank)?.let { "agents: $it" },
                instructions.size.takeIf { it > 0 }?.let { "instructions: $it" },
            ).joinToString(" · ")
            out += TrustItem("plugin:$name", TrustItemKind.PLUGIN, name, sha256(body + pluginDigest), detail)
        }
        config.languageServers.filter { it.plugin !in owned }.forEach { lsp ->
            out += TrustItem("lsp:${lsp.name}", TrustItemKind.LANGUAGE_SERVER, lsp.name,
                sha256("${lsp.command}\u0000${lsp.args}\u0000${lsp.env}\u0000${lsp.extensions.entries.sortedBy { it.key }}\u0000${lsp.initializationOptions?.toString().orEmpty()}" +
                    codeFilesDigest(listOf(lsp.command) + lsp.args,
                        listOfNotNull(lsp.root.takeIf { it.isNotBlank() }?.let { java.io.File(it) }, workspaceRoot))),
                (listOf(lsp.command) + lsp.args).joinToString(" "))
        }
        config.pluginBins.filter { bin -> config.plugins.none { it.owns(bin) } }.forEach { bin ->
            val dir = java.io.File(bin)
            val digest = if (dir.isDirectory) directoryDigest(dir) else ""
            out += TrustItem("bin:$bin", TrustItemKind.PLUGIN_BIN, bin.substringAfterLast('/'),
                sha256(bin + digest), bin)
        }
        return out
    }


    // --- Referenced code files -------------------------------------------------
    //
    // Approving a server used to approve only its config text: editing the
    // server.js it runs never asked again. The hash now also covers the
    // contents of code files the config references (command/args/hook
    // tokens that name a file under the workspace or plugin root), bounded
    // so a huge tree cannot stall the approval check. A reference that
    // resolves outside those roots (a symlink out of the workspace, a
    // ../ escape, an absolute path elsewhere) hashes as an external
    // marker naming its canonical target, plus the target's content
    // digest for script-like files, so editing or repointing it asks
    // again; system binaries hash by path only. A referenced file that
    // does not exist yet hashes as "missing", so creating it changes
    // the hash and asks again.

    private const val MAX_CODE_FILES = 32
    private const val MAX_CODE_FILE_BYTES = 2L * 1024 * 1024
    private val scriptExtensions = setOf(
        "js", "mjs", "cjs", "ts", "mts", "cts", "py", "sh", "bash", "zsh", "rb", "pl",
        "php", "lua", "jar", "json", "toml", "yaml", "yml",
    )

    private fun tokens(command: String): List<String> =
        command.split(Regex("\\s+")).map { it.trim('\'', '"', ';', ',') }.filter { it.isNotEmpty() }

    /** Digest of referenced code files, or "" when the config references none we can hash. */
    internal fun codeFilesDigest(rawTokens: List<String>, bases: List<java.io.File>): String {
        if (bases.isEmpty()) return ""
        val canonicalBases = bases.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        if (canonicalBases.isEmpty()) return ""
        val files = linkedMapOf<String, java.io.File>()
        val external = linkedMapOf<String, String>()
        for (raw in rawTokens) {
            val cleaned = raw.trim('\'', '"', ';', ',')
            // --config=server.js and FOO=server.js both name the file after '='.
            val token = if ('=' in cleaned && !cleaned.startsWith("/")) cleaned.substringAfter('=') else cleaned
            val expanded = expandRootVars(token, canonicalBases)
            if (!looksLikeCodeFile(expanded)) continue
            val candidate = resolveUnderBases(expanded, canonicalBases)
            if (candidate != null) {
                files[candidate.path] = candidate
            } else {
                // Outside every base: never omit it, or a symlink retarget
                // or an edit to the outside file would stay invisible
                // after the first approval.
                val marker = externalMarker(expanded, canonicalBases) ?: continue
                external[marker] = marker
            }
            if (files.size + external.size >= MAX_CODE_FILES) break
        }
        if (files.isEmpty() && external.isEmpty()) return ""
        return external.values.sorted().joinToString("") { "\n$it" } +
            files.values.sortedBy { it.path }.joinToString("") { file ->
            val label = canonicalBases.firstNotNullOfOrNull { base ->
                file.path.removePrefix(base.path + java.io.File.separator)
                    .takeIf { it != file.path }
            } ?: file.name
            "\nfile:$label:" + fileDigest(file)
        }
    }

    private fun expandRootVars(token: String, bases: List<java.io.File>): String {
        var out = token
        for (name in listOf("CLAUDE_PLUGIN_ROOT", "PLUGIN_ROOT", "PWD", "WORKSPACE_ROOT")) {
            out = out.replace("\${$name}", bases.first().path).replace("\$" + name, bases.first().path)
        }
        return out
    }

    private fun looksLikeCodeFile(token: String): Boolean {
        if (token.isBlank() || token.startsWith("-") || "://" in token) return false
        val name = token.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return '/' in token || ext in scriptExtensions
    }

    /** The file [token] names, only when it stays under one of [bases] (symlinks included). */
    private fun resolveUnderBases(token: String, bases: List<java.io.File>): java.io.File? {
        val candidates = if (token.startsWith("/")) listOf(java.io.File(token))
            else bases.map { java.io.File(it, token) }
        for (candidate in candidates) {
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            if (bases.any { canonical.path == it.path || canonical.path.startsWith(it.path + java.io.File.separator) }) {
                return canonical
            }
        }
        return null
    }

    private val systemPrefixes = listOf("/system/", "/vendor/", "/apex/", "/bin/", "/usr/bin/", "/usr/lib/")

    /**
     * Hash contribution of a referenced file outside every base: its
     * canonical path (so repointing a symlink changes the hash) and, for
     * script-like files outside system folders, its content digest (so
     * editing the target changes it too). Null only when the token names
     * nothing resolvable at all.
     */
    private fun externalMarker(token: String, bases: List<java.io.File>): String? {
        val candidates = if (token.startsWith("/")) listOf(java.io.File(token))
            else bases.map { java.io.File(it, token) }
        // Prefer a candidate that exists (or is a symlink, even broken);
        // otherwise the first candidate still names where it would appear.
        val chosen = candidates.firstOrNull {
            it.exists() || java.nio.file.Files.isSymbolicLink(it.toPath())
        } ?: candidates.firstOrNull() ?: return null
        val canonical = runCatching { chosen.canonicalFile }.getOrNull() ?: return null
        val ext = canonical.name.substringAfterLast('.', "").lowercase()
        val digest = when {
            systemPrefixes.any { canonical.path.startsWith(it) } -> "system"
            !canonical.isFile -> "missing"
            ext in scriptExtensions || ext.isEmpty() -> fileDigest(canonical)
            else -> "present"
        }
        return "external:${canonical.path}:$digest"
    }

    private val digestCache = mutableMapOf<String, String>()

    internal fun fileDigest(file: java.io.File): String {
        if (!file.isFile) return "missing"
        val length = file.length()
        // Small files hash fresh every time, so a same-size edit in the same
        // millisecond still re-prompts; only large files use the cache.
        val cacheKey = if (length > 256 * 1024) "${file.path}|$length|${file.lastModified()}" else null
        if (cacheKey != null) synchronized(digestCache) { digestCache[cacheKey]?.let { return it } }
        val digest = runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                if (length <= MAX_CODE_FILE_BYTES) {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                    }
                } else {
                    // Bounded sample of a huge file: size plus head and tail.
                    md.update(length.toString().toByteArray())
                    val head = ByteArray(64 * 1024)
                    val headRead = input.read(head)
                    if (headRead > 0) md.update(head, 0, headRead)
                    java.io.RandomAccessFile(file, "r").use { raf ->
                        raf.seek(length - 64 * 1024)
                        val tail = ByteArray(64 * 1024)
                        val tailRead = raf.read(tail)
                        if (tailRead > 0) md.update(tail, 0, tailRead)
                    }
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("unreadable")
        if (cacheKey != null) synchronized(digestCache) {
            if (digestCache.size > 256) digestCache.clear()
            digestCache[cacheKey] = digest
        }
        return digest
    }

    /** Bounded digest of a bin folder: file names and contents, capped count and depth. */
    internal fun directoryDigest(dir: java.io.File): String {
        val entries = runCatching {
            dir.walkTopDown().maxDepth(3)
                .filter { it.isFile || java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .take(MAX_CODE_FILES + 1).toList()
        }.getOrDefault(emptyList())
        if (entries.isEmpty()) return ":empty"
        val capped = entries.take(MAX_CODE_FILES)
        val body = capped.sortedBy { it.path }.joinToString("") { file ->
            val relative = file.path.removePrefix(dir.path + java.io.File.separator)
            // A symlinked file hashes its target's content via fileDigest;
            // naming the canonical target too makes a retarget visible
            // even when the new target has identical content, and a
            // symlinked folder (never descended) still contributes.
            val link = if (java.nio.file.Files.isSymbolicLink(file.toPath()))
                "->" + runCatching { file.canonicalPath }.getOrDefault("?") else ""
            "\n" + relative + link + ":" + fileDigest(file)
        }
        return body + if (entries.size > MAX_CODE_FILES) "\n…more" else ""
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
     * servers and bin folders — and only approved plugins' skills, agents,
     * instructions, references and summaries, so a declined plugin cannot
     * still steer the model or hand it support scripts to run. Workspace
     * instructions, workspace skills and permissions stay as they are.
     * Blocking everything (no approved keys) therefore strips every plugin
     * component, including skills-only plugins.
     */
    fun restrict(config: HarnessConfig, approvedKeys: Set<String>): HarnessConfig {
        val plugins = config.plugins.filter { "plugin:${it.name}" in approvedKeys }
        val pluginNames = plugins.map { it.name }.toSet()
        val allPluginNames = (config.plugins.map { it.name } + config.pluginSummaries.map { it.name }).toSet()
        val approvedPluginNames = allPluginNames.filter { "plugin:$it" in approvedKeys }.toSet()
        val unapproved = allPluginNames - approvedPluginNames
        fun belongsToUnapproved(key: String, owner: String?): Boolean =
            owner in unapproved || unapproved.any { key.startsWith("$it:") }
        return config.copy(
            servers = config.servers.filter { "server:${it.name}" in approvedKeys },
            plugins = plugins,
            languageServers = config.languageServers.filter {
                if (it.plugin in allPluginNames) it.plugin in approvedPluginNames else "lsp:${it.name}" in approvedKeys
            },
            pluginBins = config.pluginBins.filter { bin ->
                val owner = config.plugins.firstOrNull { it.owns(bin) }
                if (owner != null) owner.name in pluginNames else "bin:$bin" in approvedKeys
            },
            skills = config.skills.filterNot { (key, skill) -> belongsToUnapproved(key, skill.plugin) },
            agents = config.agents.filterNot { (key, _) -> belongsToUnapproved(key, null) },
            instructions = config.instructions.filterNot { it.plugin in unapproved },
            references = config.references.filterNot { it.plugin in unapproved },
            pluginSummaries = config.pluginSummaries.filter { it.name in approvedPluginNames },
        )
    }
}
