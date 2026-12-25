package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.GenerationMetadata
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.ProviderMessageState
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Exact captured keepalive prefix, persisted across process death and
 * app update.
 *
 * Reconstruction from the frozen-system/tool-schema snapshots plus DB
 * history is a re-derivation: any transform difference between the
 * captured working list and the DB slice (hygiene, image boundary,
 * annotation) makes the hash check fail, and the ping stops with
 * "exact prefix unavailable after process restart" — on device that
 * forfeited keepalive after the 4.1-73 update and the returning
 * request missed the whole 443,820-token prefix. Persisting the exact
 * captured pieces removes the re-derivation: the worker replays these
 * bytes and still verifies them against the schedule-time hashes
 * before pinging, so a stale or foreign file can never bill a cold
 * call.
 *
 * Privacy and bounds: one file per session under noBackupFilesDir
 * (never cloud backup or device transfer, same class as the frozen
 * system snapshots), named by session hash. Content is the system
 * prompt, tool schemas, and stable message wire fields — the same
 * material the chat DB already holds. Capped per file and by file
 * count with LRU eviction; an oversized prefix simply is not stored
 * and reconstruction remains the fallback. Deleted only when the
 * chat itself is deleted or truncated (or a policy block forbids
 * resending it): every other stop, cancel, gate failure, failed
 * ping, and app update keeps the bytes, because replay re-verifies
 * system, tools, routing, and the history head before billing, so
 * retained bytes can never bill a cold call, while purging them
 * forfeited the whole prefix when the stop reason later cleared
 * (key restored, catalog fixed by an update, provider switched
 * back). Overwritten at every schedule. Replay binding is content,
 * not generation or app
 * version: the caller accepts stored bytes only when the recorded
 * system/tools hashes and routing identity still match (see
 * keepaliveStoredPrefixAcceptable), so an app update or a
 * generation restamp alone never discards a prefix whose system,
 * tools, and routing are unchanged, while a changed system, tool
 * list, or route still rejects it before any billed ping.
 */
internal class KeepalivePrefixStore(
    private val dir: File,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxFiles: Int = MAX_FILES,
) {
    data class Stored(
        val generation: String,
        val systemPrompt: String,
        val tools: List<ToolSchema>,
        val messages: List<ChatMessage>,
        /** Chat vs code snapshot kind; null in files from older builds. */
        val chat: Boolean? = null,
        /**
         * Routing identity captured with the prefix. Null in files
         * from older builds, which then prove routing through the
         * schedule record's hashes alone. Additive fields: older
         * builds ignore them, so FORMAT_VERSION stays 1 and a file
         * survives upgrade and downgrade alike.
         */
        val providerId: String? = null,
        val model: String? = null,
        val baseUrl: String? = null,
        val protocol: String? = null,
        val cacheRoutingClass: String? = null,
    )

    private val lock = Any()

    private fun fileFor(sessionId: String): File =
        File(dir, FrozenSystemCache.sha256(sessionId) + ".json")

    /**
     * True when stored. Oversized or failed writes return false;
     * never throws, and never destroys the previously stored
     * prefix: the old bytes stay replayable until the new file is
     * fully written, synced, and renamed over them. (The old
     * rename fallback deleted the target first, so a failed
     * second rename left no prefix at all.) [protectedSessionIds]
     * are chats with live coverage registration; LRU eviction
     * takes unprotected files first, so scheduling many small
     * chats cannot evict a covered chat's exact prefix out from
     * under its scheduled ping.
     */
    fun save(
        sessionId: String,
        stored: Stored,
        protectedSessionIds: Set<String> = emptySet(),
    ): Boolean = synchronized(lock) {
        runCatching {
            val bytes = encode(stored).toByteArray(Charsets.UTF_8)
            if (bytes.size.toLong() > maxFileBytes) return false
            dir.mkdirs()
            val target = fileFor(sessionId)
            val tmp = File(dir, target.name + ".tmp-" + System.nanoTime())
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                check(tmp.length() == bytes.size.toLong()) {
                    "keepalive prefix short write"
                }
                if (!tmp.renameTo(target)) {
                    // Same-directory rename over an existing file
                    // can fail on some filesystems; move with
                    // replace instead of deleting the good target
                    // first and hoping the retry lands.
                    java.nio.file.Files.move(
                        tmp.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                target.setLastModified(System.currentTimeMillis())
            } finally {
                tmp.delete()
            }
            prune(
                keep = target,
                protectedNames = protectedSessionIds
                    .map { fileFor(it).name }.toSet(),
            )
            true
        }.getOrDefault(false)
    }

    /** Stored prefix for [sessionId] when its generation matches, else null. */
    fun load(sessionId: String, generation: String): Stored? =
        loadForReplay(sessionId)?.takeIf { it.generation == generation }

    /**
     * Stored prefix for [sessionId], any generation. Generation is
     * a schedule stamp, not proof of content: a restamp, a crash
     * between record and prefix save, or an app update must not
     * discard bytes whose system, tools, and routing still match
     * the record. The caller verifies that content binding before
     * billing (keepaliveStoredPrefixAcceptable); this only reads.
     */
    fun loadForReplay(sessionId: String): Stored? = synchronized(lock) {
        runCatching {
            val file = fileFor(sessionId)
            if (!file.isFile || file.length() > maxFileBytes) return null
            val stored = decode(file.readText(Charsets.UTF_8)) ?: return null
            file.setLastModified(System.currentTimeMillis())
            stored
        }.getOrNull()
    }

    /**
     * Exact attached tool bytes for [sessionId]/[chat], any generation.
     * Freeze-recovery fallback only: when the tool-schema snapshot is
     * corrupt, replaying these last-sent bytes beats rebuilding from
     * live candidates. Generation is not checked (that guard is for
     * billed ping replay); kind is, and legacy files without a kind
     * never serve as fallback for the wrong snapshot.
     */
    fun loadTools(sessionId: String, chat: Boolean): List<ToolSchema>? = synchronized(lock) {
        runCatching {
            val file = fileFor(sessionId)
            if (!file.isFile || file.length() > maxFileBytes) return null
            val stored = decode(file.readText(Charsets.UTF_8)) ?: return null
            if (stored.chat != chat) return null
            stored.tools.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun delete(sessionId: String) {
        synchronized(lock) { runCatching { fileFor(sessionId).delete() } }
    }

    fun deleteAll() {
        synchronized(lock) {
            runCatching {
                dir.listFiles()?.filter { FILE_NAME.matches(it.name) }
                    ?.forEach { it.delete() }
            }
        }
    }

    private fun prune(keep: File, protectedNames: Set<String> = emptySet()) {
        // Only stale tmp files: another store instance (freeze
        // recovery constructs its own) may be mid-save, and
        // deleting its in-flight tmp turned that save into a
        // failed rename. A crashed save's tmp ages out here.
        val staleBefore = System.currentTimeMillis() - TMP_STALE_MS
        dir.listFiles()
            ?.filter { it.name.contains(".tmp-") && it.lastModified() < staleBefore }
            ?.forEach { it.delete() }
        while (true) {
            val files = dir.listFiles()
                ?.filter { it.isFile && FILE_NAME.matches(it.name) }
                .orEmpty()
            if (files.size <= maxFiles &&
                files.sumOf { it.length() } <= MAX_TOTAL_BYTES) return
            // Unprotected LRU first. Protected (live coverage)
            // files evict only when nothing else can go, and the
            // just-saved file never evicts itself; if protected
            // files alone exceed the caps, keep them and exceed
            // the soft total rather than strand a scheduled ping
            // (covered chats are capped at 3 by policy, each file
            // at maxFileBytes, so this stays bounded).
            val candidates = files.filter { it != keep }
            val victim = candidates
                .filter { it.name !in protectedNames }
                .minByOrNull { it.lastModified() }
                ?: return
            victim.delete()
        }
    }

    private fun encode(stored: Stored): String = buildJsonObject {
        put("version", FORMAT_VERSION)
        stored.chat?.let { put("chat", it) }
        stored.providerId?.let { put("providerId", it) }
        stored.model?.let { put("model", it) }
        stored.baseUrl?.let { put("baseUrl", it) }
        stored.protocol?.let { put("protocol", it) }
        stored.cacheRoutingClass?.let { put("cacheRoutingClass", it) }
        put("generation", stored.generation)
        put("system", stored.systemPrompt)
        putJsonArray("tools") {
            stored.tools.forEach { tool ->
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("parameters", tool.parametersJson.toString())
                })
            }
        }
        putJsonArray("messages") {
            stored.messages.filterNot { it.ephemeral }.forEach { add(encodeMessage(it)) }
        }
    }.toString()

    private fun encodeMessage(m: ChatMessage): JsonObject = buildJsonObject {
        put("role", m.role.name)
        put("text", m.text)
        m.toolCallId?.let { put("toolCallId", it) }
        m.toolName?.let { put("toolName", it) }
        put("isError", m.isError)
        put("thinking", m.thinking)
        m.id?.let { put("id", it) }
        put("createdAt", m.createdAt)
        putJsonArray("toolCalls") {
            m.toolCalls.forEach { call ->
                add(buildJsonObject {
                    put("id", call.id)
                    put("name", call.name)
                    put("argumentsJson", call.argumentsJson)
                    call.responseProviderId?.let { put("responseProviderId", it) }
                    putJsonArray("responseReasoning") {
                        call.responseReasoning.forEach { add(it) }
                    }
                })
            }
        }
        putJsonArray("images") {
            m.images.forEach { image ->
                add(buildJsonObject {
                    put("name", image.name)
                    put("mime", image.mime)
                    image.imageId?.let { put("imageId", it) }
                    image.sourceUrl?.let { put("sourceUrl", it) }
                    image.caption?.let { put("caption", it) }
                    image.width?.let { put("width", it) }
                    image.height?.let { put("height", it) }
                    image.bytes?.let { put("bytes", it) }
                    image.evictedBase64Chars?.let { put("evictedBase64Chars", it) }
                })
            }
        }
        putJsonArray("imageData") {
            m.imageData.forEach { data ->
                add(buildJsonObject {
                    put("mime", data.mime)
                    put("base64", data.base64)
                })
            }
        }
        m.generation.state?.let { state ->
            putJsonObject("state") {
                put("providerId", state.providerId)
                put("endpointHash", state.endpointHash)
                put("model", state.model)
                put("format", state.format)
                state.contentDigest?.let { put("contentDigest", it) }
                putJsonArray("items") { state.items.forEach { add(it) } }
            }
        }
    }

    private fun decode(text: String): Stored? {
        val root = Json.parseToJsonElement(text).jsonObject
        // Version is a format hint, not a discard gate: any
        // positive version whose fields parse strictly below is
        // read, and the caller's system/tools/routing hash check
        // decides replay. Rejecting a newer-or-older version here
        // discarded the exact prefix on every app update that
        // touched the format, even with identical wire bytes.
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: return null
        if (version < 1) return null
        val generation = root["generation"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        val system = root["system"]?.jsonPrimitive?.contentOrNull ?: return null
        val tools = (root["tools"] as? kotlinx.serialization.json.JsonArray)
            ?.map { element ->
                val obj = element.jsonObject
                ToolSchema(
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return null,
                    description = obj["description"]?.jsonPrimitive?.contentOrNull
                        ?: return null,
                    parametersJson = Json.parseToJsonElement(
                        obj["parameters"]?.jsonPrimitive?.contentOrNull ?: return null,
                    ) as? JsonObject ?: return null,
                )
            } ?: return null
        val messages = (root["messages"] as? kotlinx.serialization.json.JsonArray)
            ?.map { decodeMessage(it.jsonObject) ?: return null }
            ?: return null
        val chat = root["chat"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull()
        fun field(name: String): String? =
            root[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return Stored(
            generation, system, tools, messages, chat,
            providerId = field("providerId"),
            model = field("model"),
            baseUrl = field("baseUrl"),
            protocol = field("protocol"),
            cacheRoutingClass = field("cacheRoutingClass"),
        )
    }

    private fun decodeMessage(obj: JsonObject): ChatMessage? {
        fun str(name: String): String? = obj[name]?.jsonPrimitive?.contentOrNull
        val role = runCatching { Role.valueOf(str("role") ?: return null) }
            .getOrNull() ?: return null
        val toolCalls = obj["toolCalls"]?.jsonArray?.map { element ->
            val call = element.jsonObject
            fun cstr(name: String): String? = call[name]?.jsonPrimitive?.contentOrNull
            ToolCallData(
                id = cstr("id") ?: return null,
                name = cstr("name") ?: return null,
                argumentsJson = cstr("argumentsJson") ?: return null,
                responseReasoning = call["responseReasoning"]?.jsonArray
                    ?.map { it.jsonObject } ?: emptyList(),
                responseProviderId = cstr("responseProviderId"),
            )
        } ?: emptyList()
        val images = obj["images"]?.jsonArray?.map { element ->
            val image = element.jsonObject
            fun istr(name: String): String? = image[name]?.jsonPrimitive?.contentOrNull
            ImageRef(
                name = istr("name") ?: return null,
                mime = istr("mime") ?: return null,
                imageId = istr("imageId"),
                sourceUrl = istr("sourceUrl"),
                caption = istr("caption"),
                width = image["width"]?.jsonPrimitive?.intOrNull,
                height = image["height"]?.jsonPrimitive?.intOrNull,
                bytes = image["bytes"]?.jsonPrimitive?.longOrNull,
                evictedBase64Chars = image["evictedBase64Chars"]
                    ?.jsonPrimitive?.intOrNull,
            )
        } ?: emptyList()
        val imageData = obj["imageData"]?.jsonArray?.map { element ->
            val data = element.jsonObject
            ImageData(
                mime = data["mime"]?.jsonPrimitive?.contentOrNull ?: return null,
                base64 = data["base64"]?.jsonPrimitive?.contentOrNull ?: return null,
            )
        } ?: emptyList()
        val state = obj["state"]?.jsonObject?.let { s ->
            fun sstr(name: String): String? = s[name]?.jsonPrimitive?.contentOrNull
            ProviderMessageState(
                providerId = sstr("providerId") ?: return null,
                endpointHash = sstr("endpointHash") ?: return null,
                model = sstr("model") ?: return null,
                format = sstr("format") ?: return null,
                items = s["items"]?.jsonArray?.map { it.jsonObject } ?: emptyList(),
                contentDigest = sstr("contentDigest"),
            )
        }
        return ChatMessage(
            role = role,
            text = str("text") ?: return null,
            toolCalls = toolCalls,
            toolCallId = str("toolCallId"),
            toolName = str("toolName"),
            isError = obj["isError"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: false,
            thinking = str("thinking") ?: "",
            images = images,
            imageData = imageData,
            id = str("id"),
            createdAt = obj["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            generation = GenerationMetadata(state = state),
        )
    }

    companion object {
        const val FORMAT_VERSION = 1
        // 8MB covers a ~1M-token text prefix with room; image-heavy
        // prefixes past the cap fall back to reconstruction.
        const val MAX_FILE_BYTES = 8L * 1024 * 1024
        // 8 chats covered before LRU eviction, bounded by total bytes in
        // prune so disk use cannot grow as maxFileBytes x maxFiles.
        const val MAX_FILES = 8
        const val MAX_TOTAL_BYTES = 24L * 1024 * 1024
        /** In-flight saves finish in well under this; older tmp is crash debris. */
        const val TMP_STALE_MS = 60L * 60L * 1000L
        private val FILE_NAME = Regex("[0-9a-f]{64}\\.json")
    }
}
