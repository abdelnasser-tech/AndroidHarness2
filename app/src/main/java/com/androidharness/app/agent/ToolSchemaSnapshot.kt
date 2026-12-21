package com.androidharness.app.agent

import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ToolSearchTool
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Per-session tool-schema snapshot, persisted across turns and process
 * restarts. Provider prompt caches match the tool list from the head, so
 * once a schema has been attached in a session it is never removed,
 * reordered, or rewritten:
 *
 * - Exact schemas and order are stored versioned on disk (when [dir] is
 *   set) and reused verbatim, even if the live tool later changes its
 *   description or parameters.
 * - A tool that becomes unavailable (MCP server gone, switch off, policy
 *   deny, workspace change) keeps its attached schema as a permanent stub
 *   and is gated at execution through [ToolSnapshotResult.blockedTools]
 *   instead of being deleted from the middle of the prefix.
 * - Newly appearing tools only append: new core tools append to the
 *   attached list, newly discovered deferred tools append to the deferred
 *   index in first-seen order, and a deferred tool appends to the attached
 *   list when it is loaded. Nothing ever inserts into the middle.
 * - Turning deferral off appends every available tool; turning it back on
 *   never removes the ones that attached while it was off.
 *
 * Chat and code keep separate snapshots for the same session id, matching
 * the frozen system key. Call [invalidate] on session deletion only.
 * Disk use is bounded by session count and total bytes with least
 * recently used eviction; an unknown future format version is never
 * overwritten, it is served from memory for the life of the process.
 */
class ToolSchemaSnapshotStore(
    private val dir: File? = null,
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTools: Int = MAX_TOOLS,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
) {
    init {
        require(maxSessions > 0 && maxTools > 0)
        require(maxFileBytes > 0 && maxTotalBytes > 0)
    }

    data class State(
        val chat: Boolean,
        /** Deferral has activated at least once in this session. */
        val deferralActive: Boolean,
        /** Exact attached schemas in wire order. Only ever appended to. */
        val attached: List<ToolSchema>,
        /**
         * Every deferrable tool ever seen, exact schema, first-seen order.
         * The deferred index lists all of these, loaded or not, so loading
         * a tool never changes the index bytes.
         */
        val knownDeferred: List<ToolSchema>,
        /** False for a snapshot read from a newer format version. */
        val persistable: Boolean = true,
    )

    data class Result(
        val attached: List<ToolSchema>,
        /** Deferred tools tool_search may still load this round. */
        val deferred: List<ToolSchema>,
        /** Deferred index section for the committed harness context. */
        val index: String,
        /** Execution gating for stub tools, by name, with refusal text. */
        val blockedTools: Map<String, String>,
        val deferralActive: Boolean,
    )

    private val lock = Any()
    private val memory = object : LinkedHashMap<String, State>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>) =
            size > maxSessions
    }

    /**
     * Merges this round's available [candidates] into the session snapshot
     * and returns what to send. [loaded] is every tool the conversation has
     * called or loaded in first-use order; [searchLoaded] is the subset a
     * tool_search result explicitly loaded.
     */
    suspend fun resolve(
        sessionId: String,
        chat: Boolean,
        candidates: List<ToolSchema>,
        loaded: List<String>,
        searchLoaded: List<String>,
        deferEnabled: Boolean,
    ): Result = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = memoryKey(sessionId, chat)
            val existing = memory[key] ?: loadDisk(sessionId, chat)?.also { memory[key] = it }
            val merged = merge(existing, chat, candidates, loaded, searchLoaded, deferEnabled, maxTools)
            memory[key] = merged
            if (merged.persistable && merged != existing) persist(sessionId, merged)
            result(merged, candidates, deferEnabled)
        }
    }

    /** Session deletion only. Drops both kinds, memory and disk. */
    fun invalidate(sessionId: String) {
        // File deletion under the same lock resolve holds, so a resolve
        // racing the deletion cannot reload and resurrect the snapshot.
        synchronized(lock) {
            memory.remove(memoryKey(sessionId, chat = true))
            memory.remove(memoryKey(sessionId, chat = false))
            dir?.let { root ->
                runCatching { fileFor(root, sessionId, chat = true).delete() }
                runCatching { fileFor(root, sessionId, chat = false).delete() }
            }
        }
    }

    internal fun diskFileCount(): Int =
        dir?.listFiles()?.count { it.isFile && FILE_NAME.matches(it.name) } ?: 0

    private fun memoryKey(sessionId: String, chat: Boolean): String =
        FrozenSystemCache.sha256(sessionId) + if (chat) "|chat" else "|code"

    private fun fileFor(root: File, sessionId: String, chat: Boolean): File =
        File(root, FrozenSystemCache.sha256(sessionId) + if (chat) "-chat.json" else "-code.json")

    private fun result(state: State, candidates: List<ToolSchema>, deferEnabled: Boolean): Result {
        val candidateNames = candidates.mapTo(HashSet()) { it.name }
        val attachedNames = state.attached.mapTo(HashSet()) { it.name }
        val deferring = deferEnabled && state.deferralActive
        val blocked = LinkedHashMap<String, String>()
        for (schema in state.attached) {
            val name = schema.name
            val executable = name in candidateNames ||
                (name == ToolSearchTool.NAME && deferring)
            if (!executable) blocked[name] = stubMessage(name)
        }
        for (schema in state.knownDeferred) {
            val name = schema.name
            if (name !in attachedNames && name !in candidateNames && name !in blocked) {
                blocked[name] = unavailableMessage(name)
            }
        }
        return Result(
            attached = state.attached,
            deferred = if (deferring) {
                state.knownDeferred.filter { it.name !in attachedNames }
            } else {
                emptyList()
            },
            index = if (deferring) DeferredTools.indexOrdered(state.knownDeferred) else "",
            blockedTools = blocked,
            deferralActive = state.deferralActive,
        )
    }

    // -- Persistence -------------------------------------------------------

    private fun loadDisk(sessionId: String, chat: Boolean): State? {
        val root = dir ?: return null
        val file = fileFor(root, sessionId, chat)
        if (!file.isFile) return null
        if (file.length() > maxFileBytes) {
            file.delete()
            return null
        }
        val decoded = runCatching { decode(file.readText(Charsets.UTF_8), chat) }.getOrNull()
        if (decoded == null) {
            // Corrupt or torn beyond the atomic rename: rebuild from the
            // live candidates and history instead of failing the turn.
            file.delete()
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        return decoded
    }

    private fun persist(sessionId: String, state: State) {
        val root = dir ?: return
        val bytes = encode(state).toByteArray(Charsets.UTF_8)
        // Oversized snapshots stay memory-only rather than breaking the
        // disk bound; appends past the cap rebuild after process death.
        if (bytes.size.toLong() > maxFileBytes) return
        runCatching {
            root.mkdirs()
            val target = fileFor(root, sessionId, state.chat)
            val tmp = File(root, target.name + ".tmp-" + System.nanoTime())
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    target.delete()
                    check(tmp.renameTo(target)) { "tool snapshot rename failed" }
                }
                target.setLastModified(System.currentTimeMillis())
                pruneDisk(root, keep = target)
            } finally {
                tmp.delete()
            }
        }
    }

    /** Bounded eviction. Caller holds [lock]. [keep] is never evicted. */
    private fun pruneDisk(root: File, keep: File) {
        root.listFiles()?.filter { it.name.contains(".tmp-") }?.forEach { it.delete() }
        while (true) {
            val files = root.listFiles()
                ?.filter { it.isFile && FILE_NAME.matches(it.name) }
                .orEmpty()
            if (files.size <= maxSessions && files.sumOf { it.length() } <= maxTotalBytes) return
            val victim = files.filter { it != keep }.minByOrNull { it.lastModified() } ?: return
            victim.delete()
        }
    }

    private fun encode(state: State): String = buildJsonObject {
        put("version", FORMAT_VERSION)
        put("chat", state.chat)
        put("deferralActive", state.deferralActive)
        put("attached", encodeSchemas(state.attached))
        put("knownDeferred", encodeSchemas(state.knownDeferred))
        put("checksum", checksum(state))
    }.toString()

    private fun encodeSchemas(schemas: List<ToolSchema>): JsonArray = buildJsonArray {
        schemas.forEach { schema ->
            add(buildJsonObject {
                put("name", schema.name)
                put("description", schema.description)
                // Raw JSON text, so parameter key order and number literals
                // round-trip exactly as they went on the wire.
                put("parameters", schema.parametersJson.toString())
            })
        }
    }

    private fun decode(text: String, chat: Boolean): State? {
        val root = Json.parseToJsonElement(text).jsonObject
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: return null
        if (version != FORMAT_VERSION) {
            // A newer app wrote this. Never overwrite it from an older
            // build; serve a memory-only snapshot for this process.
            return State(chat, deferralActive = false, attached = emptyList(),
                knownDeferred = emptyList(), persistable = false)
        }
        if (root["chat"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() != chat) return null
        val state = State(
            chat = chat,
            deferralActive = root["deferralActive"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: return null,
            attached = decodeSchemas(root["attached"] as? JsonArray ?: return null) ?: return null,
            knownDeferred = decodeSchemas(root["knownDeferred"] as? JsonArray ?: return null)
                ?: return null,
        )
        if (root["checksum"]?.jsonPrimitive?.contentOrNull != checksum(state)) return null
        val names = state.attached.map { it.name }
        if (names.size != names.toSet().size) return null
        val deferredNames = state.knownDeferred.map { it.name }
        if (deferredNames.size != deferredNames.toSet().size) return null
        return state
    }

    private fun decodeSchemas(array: JsonArray): List<ToolSchema>? {
        val schemas = ArrayList<ToolSchema>(array.size)
        for (element in array) {
            val obj = element as? JsonObject ?: return null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null
            val description = obj["description"]?.jsonPrimitive?.contentOrNull ?: return null
            val parameters = obj["parameters"]?.jsonPrimitive?.contentOrNull ?: return null
            val parametersJson = Json.parseToJsonElement(parameters) as? JsonObject ?: return null
            schemas += ToolSchema(name, description, parametersJson)
        }
        return schemas
    }

    private fun checksum(state: State): String {
        val fields = ArrayList<String>()
        fields += FORMAT_VERSION.toString()
        fields += state.chat.toString()
        fields += state.deferralActive.toString()
        fields += state.attached.size.toString()
        state.attached.forEach { fields += listOf(it.name, it.description, it.parametersJson.toString()) }
        fields += state.knownDeferred.size.toString()
        state.knownDeferred.forEach { fields += listOf(it.name, it.description, it.parametersJson.toString()) }
        return FrozenSystemCache.sha256(fields.joinToString("") { "${it.length}:${it};" })
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_SESSIONS = 64
        const val MAX_TOOLS = 1024
        const val MAX_FILE_BYTES = 4L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

        private val FILE_NAME = Regex("[0-9a-f]{64}-(chat|code)\\.json")
        private val STUB_NAME = Regex("[A-Za-z0-9_.\\-]{1,128}")

        fun stubMessage(name: String): String =
            "$name is unavailable in this session right now. Its schema stays attached " +
                "for conversation stability, but it cannot run. Use another tool, or tell " +
                "the user it is unavailable."

        fun unavailableMessage(name: String): String =
            "$name is unavailable in this session right now and cannot run. Use another " +
                "tool, or tell the user it is unavailable."

        /** Schema for a loaded tool whose real schema no longer exists anywhere. */
        fun stubSchema(name: String): ToolSchema = ToolSchema(
            name = name,
            description = "Unavailable tool stub. $name was loaded earlier in this " +
                "conversation but is not available now, so calls to it will be refused.",
            parametersJson = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {}
            },
        )

        /**
         * Pure append-only merge. [existing] null builds the first snapshot
         * from the current split, so an existing session upgrades with the
         * attached order it already had.
         */
        internal fun merge(
            existing: State?,
            chat: Boolean,
            candidatesRaw: List<ToolSchema>,
            loadedRaw: List<String>,
            searchLoadedRaw: List<String>,
            deferEnabled: Boolean,
            maxTools: Int = MAX_TOOLS,
        ): State {
            val candidates = candidatesRaw
                .filter { it.name != ToolSearchTool.NAME }
                .distinctBy { it.name }
            val candidateByName = candidates.associateBy { it.name }
            val loaded = loadedRaw.distinct()
            val searchLoaded = searchLoadedRaw.distinct()
                .filter { STUB_NAME.matches(it) && it != ToolSearchTool.NAME }

            if (existing == null || (existing.attached.isEmpty() && existing.knownDeferred.isEmpty() && !existing.persistable)) {
                return initial(existing, chat, candidates, candidateByName, loaded, searchLoaded, deferEnabled, maxTools)
            }

            val attached = existing.attached.toMutableList()
            val attachedNames = attached.mapTo(HashSet()) { it.name }
            val knownDeferred = existing.knownDeferred.toMutableList()
            val knownNames = knownDeferred.mapTo(HashSet()) { it.name }
            var active = existing.deferralActive

            fun distinctCount(): Int = (attachedNames + knownNames).size
            fun appendAttached(schema: ToolSchema) {
                if (schema.name in attachedNames) return
                if (schema.name !in knownNames && distinctCount() >= maxTools) return
                attached += schema
                attachedNames += schema.name
            }
            fun appendKnown(schema: ToolSchema) {
                if (schema.name in knownNames) return
                if (schema.name !in attachedNames && distinctCount() >= maxTools) return
                knownDeferred += schema
                knownNames += schema.name
            }

            if (deferEnabled && !active) {
                val rest = candidates.filter {
                    it.name !in attachedNames && !DeferredTools.isCore(it.name, chat)
                }
                active = rest.size >= DeferredTools.MIN_DEFERRED ||
                    rest.sumOf { it.wireChars } >= DeferredTools.MIN_DEFERRED_CHARS ||
                    rest.any { it.name in loaded } ||
                    searchLoaded.any { it !in attachedNames }
            }

            if (!deferEnabled || !active) {
                // Everything available attaches, appended in name order.
                // A tool loaded before deferral was switched off attaches
                // its exact known schema even if it is unavailable now.
                searchLoaded.forEach { name ->
                    knownDeferred.firstOrNull { it.name == name }?.let { appendAttached(it) }
                }
                candidates.filter { it.name !in attachedNames }
                    .sortedBy { it.name }
                    .forEach { appendAttached(it) }
                if (!deferEnabled) {
                    // Loaded stubs with no surviving schema still attach.
                    searchLoaded.filter { it !in attachedNames && it !in candidateByName }
                        .forEach { name ->
                            val stub = stubSchema(name)
                            appendKnown(stub)
                            appendAttached(stub)
                        }
                }
            } else {
                // tool_search appends before the tools it loads, matching
                // the initial split where it sits in the head.
                appendAttached(ToolSearchTool.SCHEMA)
                // Loaded tools append in first-use order, exact schema from
                // the snapshot when known, stub when only the load record
                // survives. A direct call of an unknown name earns nothing.
                for (name in loaded) {
                    if (name in attachedNames || name == ToolSearchTool.NAME) continue
                    val known = knownDeferred.firstOrNull { it.name == name }
                    val candidate = candidateByName[name]
                    when {
                        known != null -> appendAttached(known)
                        candidate != null && !DeferredTools.isCore(name, chat) -> {
                            appendKnown(candidate)
                            appendAttached(candidate)
                        }
                        name in searchLoaded -> {
                            val stub = stubSchema(name)
                            appendKnown(stub)
                            appendAttached(stub)
                        }
                    }
                }
                // New core tools append; new deferred tools append to the
                // index. Known tools keep their exact snapshot schema, so
                // a live description or parameter change never rewrites
                // bytes already sent in this session.
                candidates.filter { it.name !in attachedNames && it.name !in knownNames }
                    .sortedBy { it.name }
                    .forEach { schema ->
                        if (DeferredTools.isCore(schema.name, chat)) appendAttached(schema)
                        else appendKnown(schema)
                    }
            }

            return existing.copy(
                deferralActive = active,
                attached = attached,
                knownDeferred = knownDeferred,
            )
        }

        private fun initial(
            existing: State?,
            chat: Boolean,
            candidates: List<ToolSchema>,
            candidateByName: Map<String, ToolSchema>,
            loaded: List<String>,
            searchLoaded: List<String>,
            deferEnabled: Boolean,
            maxTools: Int,
        ): State {
            val persistable = existing?.persistable ?: true
            val attached = ArrayList<ToolSchema>()
            val knownDeferred = ArrayList<ToolSchema>()
            var active = false

            if (deferEnabled) {
                val split = DeferredTools.splitLoaded(candidates, loaded, chat)
                attached += split.attached
                active = split.index.isNotEmpty() || ToolSearchTool.NAME in split.attached.map { it.name }
                if (active) {
                    // Index order starts sorted, exactly as the pre-snapshot
                    // index rendered it; later discoveries append.
                    knownDeferred += candidates
                        .filter { !DeferredTools.isCore(it.name, chat) }
                        .sortedBy { it.name }
                }
            } else {
                attached += candidates.sortedBy { it.name }
            }

            // Tools loaded before this snapshot existed whose schema is
            // gone: permanent stubs, appended after everything that was
            // already attached. Their presence proves deferral was active.
            val missingLoaded = searchLoaded.filter {
                it !in candidateByName && attached.none { schema -> schema.name == it }
            }
            if (missingLoaded.isNotEmpty()) {
                if (attached.none { it.name == ToolSearchTool.NAME }) {
                    attached += ToolSearchTool.SCHEMA
                }
                active = true
                missingLoaded.forEach { name ->
                    val stub = stubSchema(name)
                    knownDeferred += stub
                    attached += stub
                }
            }

            val attachedCapped = attached.distinctBy { it.name }.take(maxTools)
            val distinct = attachedCapped.mapTo(HashSet()) { it.name }
            val knownCapped = knownDeferred.distinctBy { it.name }.filter { schema ->
                schema.name in distinct || (distinct.size < maxTools).also { if (it) distinct += schema.name }
            }
            return State(
                chat = chat,
                deferralActive = active,
                attached = attachedCapped,
                knownDeferred = knownCapped,
                persistable = persistable,
            )
        }
    }
}
