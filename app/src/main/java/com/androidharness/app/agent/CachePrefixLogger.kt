package com.androidharness.app.agent

import android.util.Log
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ToolSchema
import java.io.File
import java.security.MessageDigest
import java.util.Collections

/**
 * Prompt-cache diagnostics, DEBUG-gated: does nothing unless
 * `adb shell setprop log.tag.CachePrefix DEBUG` (or a debug build enables
 * the tag). Adapted from PR #78 Step 0.
 *
 * Logs per request: system section hashes, tool-list hash, message hashes,
 * and every element that changed vs the previous request in the session as
 * a composite firstDiff label of at most five '+'-joined numeric components
 * (system[i], systemCount(a->b), tools[i], toolsAppend(a->b), msg[N](ROLE),
 * msgCount(a->b), append(+n), params, key, strip), optionally wrapped by a
 * change label (compaction, shrink, imageEvicted) or a firstRequest label
 * that keeps the underlying diff beside it instead of replacing it. Usage lines
 * add cached/input and hit%. No prompt text, user data, or credentials are
 * logged, only truncated SHA-256 hashes and counts.
 *
 * Snapshot rules:
 * - Only the stable history is snapshotted. Ephemeral volatile-tail
 *   messages are stripped before hashing and diffing, so a changed tail
 *   can never masquerade as a history rewrite, and a strict-prefix
 *   extension diffs as "append(+n)", not as a mutation at the tail index.
 * - Kinds are separate slots. A keepalive ping diffs against the main
 *   snapshot but never overwrites it, in memory or on disk, so the next
 *   main request still diffs against the last main request actually sent.
 * - [record] with supersede=true re-describes the same request after the
 *   list actually sent changed (auto-compaction folded the history after
 *   the first record). The diff is then computed against the last request
 *   before the superseded record, not against a list that never went out.
 * - A caller that knows why early history was rewritten passes
 *   changeLabel (compaction, shrink, imageEvicted); it wraps the diff
 *   (shrink+msg[1](TOOL)) instead of replacing it, and is omitted when
 *   the diff is only none, append, or a params/key/strip change, so a
 *   label can never turn a stable prefix into a rewrite alarm.
 * - [prepare] is read-only and returns a [Pending] carrying the label;
 *   [commit] advances the slot, request count, last diff, and (main
 *   only) the persisted snapshot, exactly once per Pending. [record]
 *   is commit(prepare(...)) for callers that send immediately.
 *
 * Hash reconciliation (K5 vs K10): this diagnostic snapshot hashes tools
 * in wire order, names included, because it must detect any byte change
 * on the wire. The Meta routing prefixHash in [CacheDiagnostics] is the
 * opposite: full frozen system only, tool names excluded, so deferred
 * loading or filtering cannot re-route the key. Do not merge the two.
 */
object CachePrefixLogger {

    const val TAG = "CachePrefix"

    /** Hash-only request identity inputs that are not in the prefix bytes. */
    data class RequestIdentity(
        val headersHash: String = "",
        val headersOrderHash: String = "",
        val safetyHash: String = "",
        /** Full 64-hex forms beside the truncated hashes above. */
        val headersHashFull: String = "",
        val headersOrderHashFull: String = "",
        val safetyHashFull: String = "",
        val keyIdentityHashFull: String = "",
        /** True only on the Anthropic wire to an origin that receives metadata.user_id. */
        val metadataUserIdSent: Boolean? = null,
        val retentionSent: Boolean? = null,
        val stripLevel: Int = -1,
        val keyIdentityHash: String = "",
        val keySlot: Int = -1,
        /** Bounded keepalive timing fields from CacheKeepaliveManager. */
        val extraDetail: String? = null,
    )

    @Volatile private var processStartedAt: Long = System.currentTimeMillis()
    @Volatile private var currentVersionCode: Int = 0

    /** Running build's versionCode; 0 before init or when unreadable. */
    internal fun currentAppVersionCode(): Int = currentVersionCode

    /** Per-session snapshot files kept on disk, newest first. */
    internal const val MAX_PERSISTED_SESSIONS = 256

    internal data class Snapshot(
        val sections: List<Pair<String, String>>,
        val toolsHash: String,
        /** Hashes of the stable (non-ephemeral) messages only, in order. */
        val messageHashes: List<String>,
        /** Hash of provider type, endpoint and model. Never the raw values. */
        val identityHash: String = "",
        /** Hash of the full raw system prompt, in order, duplicates included. */
        val systemHash: String = "",
        /** Per-tool hashes in wire order; empty for legacy snapshots. */
        val toolHashes: List<String> = emptyList(),
        /**
         * Params, effective cache-key, and effective strip hashes from
         * [com.androidharness.app.llm.PromptCachePolicy.diagnosticHashes].
         * Empty fields are unknown (legacy 7-column rows, callers that
         * supply no hashes) and suppress that diff component.
         */
        val requestHashes: CacheDiagnostics.RequestHashes =
            CacheDiagnostics.RequestHashes(),
        /**
         * Hashed keys of images this request had already evicted
         * (ContextHygiene.evictedImageKeys). Persisted in a sidecar
         * file beside the snapshot row so the first request after a
         * restart replays the exact eviction boundary instead of
         * re-deriving it from cold-start caps. Empty for legacy rows.
         */
        val evictedImageKeys: List<String> = emptyList(),
        /**
         * Hashed keys of tool results this request had already
         * truncated (ContextHygiene.truncatedToolKeys). Persisted in
         * a sidecar beside the snapshot row so the next turn or
         * restart replays the exact truncation boundary instead of
         * resurrecting full tool dumps from the DB at their old
         * indices. Empty for legacy rows.
         */
        val truncatedToolKeys: List<String> = emptyList(),
        val sentAt: Long = 0L,
        val appVersionCode: Int = 0,
        val tailHash: String = "",
        val tailCount: Int = 0,
        val tailChars: Int = 0,
        val headersHash: String = "",
        val retentionSent: Int = -1,
        val stripLevel: Int = -1,
        val keyIdentityHash: String = "",
        val keySlot: Int = -1,
        val wireHash: String = "",
        val endpointHash: String = "",
        val modelHash: String = "",
        /**
         * Per-message wire hashes including opaque provider reasoning
         * replay state. Empty on legacy snapshots, where history identity
         * reads unknown rather than same.
         */
        val wireMessageHashes: List<String> = emptyList(),
        /** Bounded per-message shape: role,textChars,imageRefs,imageData,toolCalls. */
        val messageMeta: List<String> = emptyList(),
        val prefixFloorChars: Int = 0,
        /** Hash of sent header order; empty = legacy unknown. */
        val headersOrderHash: String = "",
        /**
         * Pre-4.1-74 hash format: tool parameters and reasoning state
         * hashed in stored key order instead of deep-sorted. The wire
         * deep-sorted since 4.1-28, so a legacy hash and the current
         * hash of the same tools/messages are the same wire bytes.
         * Carried so a snapshot or keepalive record written by an older
         * build still proves same instead of reading tools=changed and
         * forfeiting keepalive across the update (device row
         * 113->118: tools[0] changed, keepalive stopped tools
         * diverged, 456,460-token prefix cold after 187 idle minutes).
         */
        val legacyToolHashes: List<String> = emptyList(),
        val legacyToolsHash: String = "",
        val legacyWireMessageHashes: List<String> = emptyList(),
        /** Pre-provider-specific message hashes, for hash-boundary equivalence. */
        val legacyMessageHashes: List<String> = emptyList(),
        /** 1 metadata.user_id sent, 0 not sent, -1 legacy unknown. */
        val metadataUserIdSent: Int = -1,
        /**
         * Full 64-hex component and aggregate hashes beside the
         * truncated fields above (each truncated value is a prefix
         * of its full form). Exact gating compares these only.
         * Per-message and per-tool full lists live in memory;
         * persisted rows carry the component/aggregate fulls in
         * column 14 but not the per-message list, so a restarted
         * process cannot prove history exact and must not claim it.
         * Empty on legacy snapshots: unknown, never exact.
         */
        val systemHashFull: String = "",
        val toolsHashFull: String = "",
        val toolHashesFull: List<String> = emptyList(),
        val messageHashesFull: List<String> = emptyList(),
        val wireMessageHashesFull: List<String> = emptyList(),
        /** Aggregate over the stable message full hashes, in order. */
        val historyHashFull: String = "",
        /** Aggregate over the wire message full hashes, in order. */
        val wireHistoryHashFull: String = "",
        val identityHashFull: String = "",
        val tailHashFull: String = "",
        val headersHashFull: String = "",
        val headersOrderHashFull: String = "",
        val keyIdentityHashFull: String = "",
        val wireHashFull: String = "",
        val endpointHashFull: String = "",
        val modelHashFull: String = "",
        /**
         * Aggregate over every gated component full hash plus the
         * whole stable history. Two snapshots with equal aggregate
         * full hashes are the same request identity; a compaction
         * replay appends its instruction, so its gate compares the
         * prefix aggregate over the baseline history instead (see
         * [exactGate]).
         */
        val aggregateHashFull: String = "",
    ) {
        // Single source of truth: requestHashes. A separate
        // constructor field let copy(requestHashes = ...) rotate
        // safety invisibly to identityDetail.
        val safetyHash: String get() = requestHashes.safetyHash
        val paramsHash: String get() = requestHashes.paramsHash
        val keyHash: String get() = requestHashes.keyHash
        val stripHash: String get() = requestHashes.stripHash
        val fieldOrderHash: String get() = requestHashes.fieldOrderHash
        val metadataUserIdHash: String get() = requestHashes.metadataUserIdHash
        val paramsHashFull: String get() = requestHashes.paramsHashFull
        val paramsNormalizedHashFull: String get() =
            requestHashes.paramsNormalizedHashFull
        val keyHashFull: String get() = requestHashes.keyHashFull
        val stripHashFull: String get() = requestHashes.stripHashFull
        val safetyHashFull: String get() = requestHashes.safetyHashFull
        val fieldOrderHashFull: String get() = requestHashes.fieldOrderHashFull
        val metadataUserIdHashFull: String get() =
            requestHashes.metadataUserIdHashFull
    }

    /**
     * One kind's slot for a session. [previous] is the snapshot before
     * [current], kept so a superseding re-record can diff against the last
     * request that actually went out. [firstBaseline] is the persisted
     * snapshot that predated the first record of this process, for the
     * same reason when [previous] does not exist yet.
     */
    private data class Slot(
        val current: Snapshot,
        val previous: Snapshot?,
        val firstBaseline: Snapshot?,
        /** First-request wrapper of this process, preserved across supersede. */
        val firstLabel: String? = null,
    )

    private val slots: MutableMap<String, Slot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Slot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Slot>) = size > 128
        },
    )
    private val requestCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastDiffs = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Hash-only main snapshots survive process restart and app update, so
    // the first request of a known chat is not mislabeled a brand-new
    // session. Section headings and message text never persist, only
    // truncated hashes. Keepalive snapshots never persist.
    //
    // One file per session under cache-prefix-snapshots/, not one shared
    // TSV: the old single file capped at 32 sessions in memory, so any
    // chat outside the 32 most recent main sessions (subagents and side
    // chats count) lost its snapshot and its first request after an
    // update read firstRequestNoSnapshot, hiding whether the prefix had
    // changed while away. Per-session files bound at 256 on disk, load
    // on demand, and a commit rewrites only its own session's row with
    // fsync, so a kill mid-write cannot take other sessions with it.
    private val persisted: MutableMap<String, Snapshot> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Snapshot>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Snapshot>) = size > 128
        },
    )
    /** Session hashes already checked on disk this process; avoids a stat per round. */
    private val diskChecked = Collections.synchronizedSet(mutableSetOf<String>())
    @Volatile private var storeDir: File? = null

    fun init(context: android.content.Context) {
        processStartedAt = System.currentTimeMillis()
        currentVersionCode = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt()
            else @Suppress("DEPRECATION") info.versionCode
        }.getOrDefault(0)
        init(context.filesDir)
    }

    internal fun init(filesDir: File) {
        val dir = File(filesDir, "cache-prefix-snapshots")
        storeDir = dir
        // Migrate the legacy shared TSV once: split it into per-session
        // files, then delete it so a cleared session cannot resurrect
        // from the stale copy on the next start.
        val legacy = File(filesDir, "cache-prefix-snapshots.tsv")
        runCatching {
            if (!legacy.exists()) return
            val rows = legacy.readLines().takeLast(MAX_PERSISTED_SESSIONS)
                .mapNotNull { decodePersisted(it) }
            rows.forEach { (sessionHash, snapshot) ->
                persisted[sessionHash] = snapshot
                diskChecked += sessionHash
                writePersisted(sessionHash, snapshot)
            }
            if (rows.isNotEmpty() || legacy.length() == 0L) legacy.delete()
        }
    }

    /** Test-only: drop every in-memory slot so the next prepare reloads from disk. */
    internal fun resetMemoryForTest() {
        synchronized(slots) { slots.clear() }
        requestCounts.clear()
        lastDiffs.clear()
        synchronized(persisted) { persisted.clear() }
        diskChecked.clear()
        storeDir = null
    }

    /**
     * One persisted main snapshot as a TSV row. The eighth column carries
     * the params, key, and strip hashes comma-joined, the ninth carries
     * timing and identity metadata, and the tenth carries per-message
     * wire hashes. The first seven columns are the previous format,
     * unchanged, so a downgrade reads the row as a legacy snapshot
     * instead of losing it entirely.
     */
    internal fun encodePersisted(sessionHash: String, snap: Snapshot): String =
        listOf(
            sessionHash, snap.identityHash, snap.toolsHash,
            snap.sections.joinToString(",") { it.second },
            snap.messageHashes.take(2000).joinToString(","),
            snap.systemHash,
            snap.toolHashes.take(2000).joinToString(","),
            listOf(snap.paramsHash, snap.keyHash, snap.stripHash, snap.safetyHash,
                snap.fieldOrderHash, snap.metadataUserIdHash).joinToString(","),
            listOf(
                snap.sentAt.toString(), snap.appVersionCode.toString(), snap.tailHash,
                snap.tailCount.toString(), snap.tailChars.toString(), snap.headersHash,
                snap.retentionSent.toString(), snap.stripLevel.toString(),
                snap.keyIdentityHash, snap.keySlot.toString(), snap.wireHash,
                snap.endpointHash, snap.modelHash,
            ).joinToString(","),
            snap.wireMessageHashes.take(2000).joinToString(","),
            snap.messageMeta.take(2000).joinToString(","),
            snap.prefixFloorChars.toString(),
            // Legacy-format hashes ride column 13 after the existing
            // fields: an older build reading this row ignores them,
            // a current build proves same across the hash-format
            // boundary instead of inventing a tools change.
            listOf(snap.headersOrderHash, snap.safetyHash,
                snap.metadataUserIdSent.toString(), snap.legacyToolsHash,
                snap.legacyToolHashes.take(2000).joinToString("."),
                snap.legacyWireMessageHashes.take(2000).joinToString("."),
                snap.legacyMessageHashes.take(2000).joinToString("."),
            ).joinToString(","),
            // Column 14: full 64-hex component/aggregate hashes
            // beside the truncated columns. Per-message full lists
            // deliberately do not persist (size, and a restart must
            // not claim history exact from aggregates alone).
            listOf(
                snap.systemHashFull, snap.toolsHashFull, snap.historyHashFull,
                snap.wireHistoryHashFull, snap.identityHashFull, snap.tailHashFull,
                snap.headersHashFull, snap.headersOrderHashFull,
                snap.keyIdentityHashFull, snap.wireHashFull, snap.endpointHashFull,
                snap.modelHashFull, snap.aggregateHashFull,
                snap.paramsHashFull, snap.keyHashFull, snap.stripHashFull,
                snap.safetyHashFull, snap.fieldOrderHashFull,
                snap.metadataUserIdHashFull, snap.paramsNormalizedHashFull,
                snap.requestHashes.paramsNormalizedHash,
            ).joinToString(","),
        ).joinToString("\t")

    /**
     * Parses a persisted row, or null for anything unrecognized. The
     * current 14-column format and legacy 7 to 13 column formats load:
     * a legacy row's system, tool, and message hashes are still exact,
     * and its missing request hashes read as unknown, which suppresses
     * params/key/strip diff components instead of inventing changes
     * against the first hashed request after an update. Older formats
     * hashed the ephemeral tail into the message list, so diffing
     * against one would invent a history mutation; dropping the row
     * yields an honest firstRequestNoSnapshot instead.
     */
    internal fun decodePersisted(line: String): Pair<String, Snapshot>? {
        val parts = line.split("\t")
        if (parts.size !in 7..14) return null
        val sessionHash = parts[0].takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return null
        val hashes = if (parts.size >= 8) {
            val fields = parts[7].split(",")
            CacheDiagnostics.RequestHashes(
                paramsHash = fields.getOrElse(0) { "" },
                keyHash = fields.getOrElse(1) { "" },
                stripHash = fields.getOrElse(2) { "" },
                safetyHash = fields.getOrElse(3) { "" },
                fieldOrderHash = fields.getOrElse(4) { "" },
                metadataUserIdHash = fields.getOrElse(5) { "" },
            ).sanitized()
        } else {
            CacheDiagnostics.RequestHashes()
        }
        val fulls = if (parts.size >= 14) parts[13].split(",") else emptyList()
        fun fullHash(index: Int): String =
            fulls.getOrNull(index)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }.orEmpty()
        val meta = if (parts.size >= 9) parts[8].split(",") else emptyList()
        fun metaLong(index: Int): Long = meta.getOrNull(index)?.toLongOrNull() ?: 0L
        fun metaInt(index: Int, fallback: Int = 0): Int =
            meta.getOrNull(index)?.toIntOrNull() ?: fallback
        fun metaHash(index: Int): String =
            meta.getOrNull(index)?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty()
        return sessionHash to Snapshot(
            sections = parts[3].split(",").filter { it.isNotBlank() }.map { "" to it },
            toolsHash = parts[2],
            messageHashes = parts[4].split(",").filter { it.isNotBlank() }.take(2000),
            identityHash = parts[1],
            systemHash = parts[5],
            toolHashes = parts[6].split(",").filter { it.isNotBlank() }.take(2000),
            // Column 13 carries the identity-input safety hash; rows
            // written before it (or with it blank) fall back to the
            // request-hashes safety hash in column 8, which is the
            // same value from diagnosticHashes.
            requestHashes = (if (hashes.safetyHash.isNotEmpty()) hashes else hashes.copy(
                safetyHash = if (parts.size >= 13) {
                    parts[12].split(",").getOrNull(1)
                        ?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty()
                } else "")).copy(
                paramsHashFull = fullHash(13), keyHashFull = fullHash(14),
                stripHashFull = fullHash(15), safetyHashFull = fullHash(16),
                fieldOrderHashFull = fullHash(17),
                metadataUserIdHashFull = fullHash(18),
                paramsNormalizedHashFull = fullHash(19),
                paramsNormalizedHash = fulls.getOrNull(20)
                    ?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty(),
            ).sanitized(),
            sentAt = metaLong(0),
            appVersionCode = metaInt(1),
            tailHash = metaHash(2),
            tailCount = metaInt(3),
            tailChars = metaInt(4),
            headersHash = metaHash(5),
            retentionSent = metaInt(6, -1),
            stripLevel = metaInt(7, -1),
            keyIdentityHash = metaHash(8),
            keySlot = metaInt(9, -1),
            wireHash = metaHash(10),
            endpointHash = metaHash(11),
            modelHash = metaHash(12),
            wireMessageHashes = if (parts.size >= 10) {
                parts[9].split(",").filter { it.matches(Regex("[0-9a-f]{16,64}")) }.take(2000)
            } else emptyList(),
            messageMeta = if (parts.size >= 11) {
                parts[10].split(",").filter {
                    it.matches(Regex("[A-Z]+:\\d+:\\d+:\\d+:\\d+(:[0-9a-f]{16}|:[01]){0,7}"))
                }.take(2000)
            } else emptyList(),
            prefixFloorChars = if (parts.size >= 12) parts[11].toIntOrNull() ?: 0 else 0,
            headersOrderHash = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(0)
                    ?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty()
            } else "",
            metadataUserIdSent = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(2)?.toIntOrNull()
                    ?.takeIf { it in -1..1 } ?: -1
            } else -1,
            legacyToolsHash = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(3)
                    ?.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty()
            } else "",
            legacyToolHashes = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(4).orEmpty().split(".")
                    .filter { it.matches(Regex("[0-9a-f]{16,64}")) }.take(2000)
            } else emptyList(),
            legacyWireMessageHashes = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(5).orEmpty().split(".")
                    .filter { it.matches(Regex("[0-9a-f]{16,64}")) }.take(2000)
            } else emptyList(),
            legacyMessageHashes = if (parts.size >= 13) {
                parts[12].split(",").getOrNull(6).orEmpty().split(".")
                    .filter { it.matches(Regex("[0-9a-f]{16,64}")) }.take(2000)
            } else emptyList(),
            systemHashFull = fullHash(0), toolsHashFull = fullHash(1),
            historyHashFull = fullHash(2), wireHistoryHashFull = fullHash(3),
            identityHashFull = fullHash(4), tailHashFull = fullHash(5),
            headersHashFull = fullHash(6), headersOrderHashFull = fullHash(7),
            keyIdentityHashFull = fullHash(8), wireHashFull = fullHash(9),
            endpointHashFull = fullHash(10), modelHashFull = fullHash(11),
            aggregateHashFull = fullHash(12),
        )
    }

    private fun persistedFile(sessionHash: String): File? =
        storeDir?.let { File(it, "$sessionHash.tsv") }

    /** Evicted-image key sidecar; separate file so the TSV row format is unchanged. */
    private fun evictedFile(sessionHash: String): File? =
        storeDir?.let { File(it, "$sessionHash.evict") }

    /** Truncated-tool key sidecar, same shape as the eviction sidecar. */
    private fun truncatedFile(sessionHash: String): File? =
        storeDir?.let { File(it, "$sessionHash.trunc") }

    /** Persisted snapshot for [sessionHash], from memory or its disk file. */
    private fun loadPersisted(sessionHash: String): Snapshot? {
        synchronized(persisted) {
            persisted.entries.firstOrNull { it.key == sessionHash }?.let { return it.value }
        }
        if (!diskChecked.add(sessionHash)) return null
        val file = persistedFile(sessionHash) ?: return null
        val snapshot = runCatching {
            if (!file.exists()) return null
            decodePersisted(file.readLines().firstOrNull() ?: return null)
                ?.takeIf { it.first == sessionHash }?.second
        }.getOrNull() ?: return null
        // Bounded hex keys only; a torn or foreign sidecar reads as
        // no replay set, never as raw names.
        val evicted = runCatching {
            evictedFile(sessionHash)?.takeIf { it.exists() }?.readLines()
                .orEmpty().filter { it.matches(Regex("[0-9a-f]{16}")) }
                .take(2000)
        }.getOrDefault(emptyList())
        val truncated = runCatching {
            truncatedFile(sessionHash)?.takeIf { it.exists() }?.readLines()
                // Legacy occurrence keys are 16 hex; occurrence-free
                // content keys are "c" + 16 hex. Filtering to 16
                // dropped every content key across restart.
                .orEmpty().filter { it.matches(Regex("[0-9a-f]{16}|c[0-9a-f]{16}")) }
                .take(2000)
        }.getOrDefault(emptyList())
        val withEvicted = snapshot.copy(
            evictedImageKeys = evicted, truncatedToolKeys = truncated)
        persisted[sessionHash] = withEvicted
        return withEvicted
    }

    /**
     * Writes one session's snapshot atomically with fsync before rename,
     * so an update install or process kill cannot leave a torn or
     * missing row for a prefix that was actually sent. Prunes the
     * directory to the newest [MAX_PERSISTED_SESSIONS] files, never the
     * one just written.
     */
    private fun writePersisted(sessionHash: String, snap: Snapshot) {
        val dir = storeDir ?: return
        runCatching {
            dir.mkdirs()
            val target = File(dir, "$sessionHash.tsv")
            val tmp = File(dir, "$sessionHash.tsv.tmp")
            java.io.FileOutputStream(tmp).use { out ->
                out.write(encodePersisted(sessionHash, snap).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                check(tmp.renameTo(target)) { "cache prefix snapshot rename failed" }
            }
            // Eviction-boundary sidecar, same atomic write. Written
            // after the snapshot row: a kill between the two leaves
            // the previous boundary, which replays a prefix at most
            // one request older, never a torn set.
            val evictTarget = File(dir, "$sessionHash.evict")
            val evictTmp = File(dir, "$sessionHash.evict.tmp")
            java.io.FileOutputStream(evictTmp).use { out ->
                out.write(snap.evictedImageKeys.joinToString("\n")
                    .toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!evictTmp.renameTo(evictTarget)) {
                evictTarget.delete()
                evictTmp.renameTo(evictTarget)
            }
            val truncTarget = File(dir, "$sessionHash.trunc")
            val truncTmp = File(dir, "$sessionHash.trunc.tmp")
            java.io.FileOutputStream(truncTmp).use { out ->
                out.write(snap.truncatedToolKeys.joinToString("\n")
                    .toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!truncTmp.renameTo(truncTarget)) {
                truncTarget.delete()
                truncTmp.renameTo(truncTarget)
            }
            val files = dir.listFiles { f -> f.name.endsWith(".tsv") }?.toList().orEmpty()
            if (files.size > MAX_PERSISTED_SESSIONS) {
                files.filter { it != target }
                    .sortedBy { it.lastModified() }
                    .take(files.size - MAX_PERSISTED_SESSIONS)
                    .forEach {
                        it.delete()
                        File(dir, it.name.removeSuffix(".tsv") + ".evict").delete()
                        File(dir, it.name.removeSuffix(".tsv") + ".trunc").delete()
                    }
            }
        }
    }

    /**
     * Label for a request with no in-memory predecessor. Distinguishes a
     * genuinely new chat from an app restart, a provider or protocol
     * switch, and a prefix that changed while the app was gone. A pure
     * append since the persisted snapshot is a restart, not a change.
     */
    internal fun firstRequestLabel(
        persistedSnapshot: Snapshot?,
        current: Snapshot,
        messages: List<ChatMessage>,
    ): String {
        if (persistedSnapshot == null) {
            val hasPriorHistory = messages.any {
                !it.ephemeral && (it.role == Role.ASSISTANT || it.role == Role.TOOL)
            }
            return if (hasPriorHistory) "firstRequestNoSnapshot" else "firstRequestNewChat"
        }
        // The wrapper keeps the underlying diff beside it: a restart that
        // only appended reads firstRequestRestart+append(+2), a prefix
        // that moved while away reads firstRequestPrefixChanged+system[1],
        // and a provider switch still names what else changed. A diff of
        // only params/key/strip is not a prefix change, so it stays a
        // restart with those components attached.
        val underlying = firstDiffComponents(persistedSnapshot, current, messages)
            .ifEmpty { listOf("none") }
        if (persistedSnapshot.identityHash.isNotBlank() && current.identityHash.isNotBlank() &&
            persistedSnapshot.identityHash != current.identityHash) {
            return composeLabel("firstRequestProviderSwitch", null, underlying)
        }
        return if (underlying.any(::isPrefixMutation)) {
            composeLabel("firstRequestPrefixChanged", null, underlying)
        } else {
            composeLabel("firstRequestRestart", null, underlying)
        }
    }

    /** Sanitized firstDiff label of the session's latest request of [kind]. */
    fun lastFirstDiff(sessionId: String, kind: String = "main"): String? =
        lastDiffs[slotKey(sessionId, kind)]

    /** Hash-only identity of the last main request actually sent. */
    data class PersistedMain(
        val systemHash: String,
        val identityHash: String,
        val requestHashes: CacheDiagnostics.RequestHashes,
        val messageHashes: List<String>,
        val toolHashes: List<String>,
        /** Full 64-hex forms beside the truncated hashes above. */
        val systemHashFull: String = "",
        val toolsHashFull: String = "",
        val historyHashFull: String = "",
        val aggregateHashFull: String = "",
    )

    /**
     * Last main snapshot for warm compaction reconstruction. The
     * in-memory slot wins in this process; after restart or update
     * the persisted row is the only proof of which frozen system
     * bytes and provider identity warmed the provider cache.
     */
    fun persistedMain(sessionId: String): PersistedMain? {
        val key = slotKey(sessionId, "main")
        val snapshot = synchronized(slots) {
            slots.entries.firstOrNull { it.key == key }?.value?.current
        } ?: loadPersisted(hash(sessionId)) ?: return null
        return PersistedMain(
            systemHash = snapshot.systemHash,
            identityHash = snapshot.identityHash,
            requestHashes = snapshot.requestHashes,
            messageHashes = snapshot.messageHashes,
            toolHashes = snapshot.toolHashes,
            systemHashFull = snapshot.systemHashFull,
            toolsHashFull = snapshot.toolsHashFull,
            historyHashFull = snapshot.historyHashFull,
            aggregateHashFull = snapshot.aggregateHashFull,
        )
    }

    /** Hash of a provider identity string, matching snapshot storage. */
    fun identityHash(identity: String): String =
        if (identity.isBlank()) "" else hash(canonicalIdentity(identity))

    /**
     * Restart detection for the eviction boundary: non-null only when
     * this process has sent nothing for the session yet but a
     * persisted main snapshot survived. Null when a main request
     * already sent this process or no snapshot survived. Callers use
     * this only to suppress soft/heap caps on the restart request;
     * the keys themselves replay every turn via [lastEvictedImageKeys].
     * An empty set is a real answer: restart, nothing was evicted.
     */
    fun restartEvictedImageKeys(sessionId: String): Set<String>? {
        val key = slotKey(sessionId, "main")
        synchronized(slots) {
            if (slots.entries.any { it.key == key }) return null
        }
        return loadPersisted(hash(sessionId))?.evictedImageKeys?.toSet()
    }

    /**
     * Evicted-image keys from the last main request actually sent,
     * in this process or persisted. Like truncation this is not
     * restart-only: history reloads from the DB every turn and the
     * DB resolves every image again, while policy eviction is
     * fold-only, so without replay a fold-evicted image resurrects
     * on the next turn in-process and rewrites every byte behind
     * it. Empty when nothing was evicted or no snapshot survived.
     */
    fun lastEvictedImageKeys(sessionId: String): Set<String> {
        val key = slotKey(sessionId, "main")
        val snapshot = synchronized(slots) {
            slots.entries.firstOrNull { it.key == key }?.value?.current
        } ?: loadPersisted(hash(sessionId))
        return snapshot?.evictedImageKeys?.toSet().orEmpty()
    }

    /**
     * Truncated-tool keys from the last main request actually sent,
     * in this process or persisted. Unlike image eviction this is
     * not restart-only: history reloads from the DB every turn, so
     * the boundary must replay on every turn's first round or the
     * full dump resurrects in-process too. Empty when nothing was
     * truncated or no snapshot survived.
     */
    fun lastTruncatedToolKeys(sessionId: String): Set<String> {
        val key = slotKey(sessionId, "main")
        val snapshot = synchronized(slots) {
            slots.entries.firstOrNull { it.key == key }?.value?.current
        } ?: loadPersisted(hash(sessionId))
        return snapshot?.truncatedToolKeys?.toSet().orEmpty()
    }

    private fun slotKey(sessionId: String, kind: String): String {
        // main, code, and chat are one session prefix in three modes;
        // every other class gets its own slot so it cannot overwrite it.
        val cls = kind.lowercase().takeIf { it in CacheDiagnostics.CACHE_CLASSES }
        val slot = if (cls == null || cls in setOf("main", "code", "chat")) "main" else cls
        return sessionId + "\u0000" + slot
    }

    private fun enabled(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

    /**
     * A prepared request: its sanitized firstDiff [label] is known, but
     * nothing has advanced yet. Hand it to [commit] once the request is
     * actually sent; dropping it (a cancelled turn, a request that never
     * went out) leaves every slot, count, last diff, and the persisted
     * main snapshot exactly as they were, so the next request still
     * diffs against the last one that really went out.
     */
    class Pending internal constructor(
        /** Sanitized composite firstDiff label for the usage row. */
        val label: String,
        internal val key: String,
        internal val sessionHash: String,
        internal val current: Snapshot,
        internal val previous: Snapshot?,
        internal val firstBaseline: Snapshot?,
        internal val supersede: Boolean,
        internal val isMain: Boolean,
        internal val firstLabel: String? = null,
        internal val logLine: (Int) -> String?,
        /** Same/changed/unknown proof versus the baseline snapshot. */
        val identityDetail: String? = null,
        /**
         * Full-hash exact gate versus the baseline (last main for
         * keepalive/compaction kinds). Exact only when every gated
         * component proved 64-hex equality; see [exactGate].
         */
        val exactGate: ExactGate = ExactGate(false, emptyList(), listOf("baseline"), false),
        internal val previousKeyIdentityHash: String = "",
        internal val previousKeySlot: Int = -1,
    ) {
        /** Identity detail with the key that actually served the request. */
        fun identityDetailWithKey(keyId: String?, keySlot: Int?): String? {
            if (keyId.isNullOrBlank() && keySlot == null) return identityDetail
            val currentHash = keyId?.takeIf { it.isNotBlank() }?.let { keyIdentityHash(it) }
            val state = when {
                previousKeyIdentityHash.isBlank() || currentHash == null -> "unknown"
                previousKeyIdentityHash == currentHash -> "same"
                else -> "changed"
            }
            val fields = identityDetail.orEmpty().split(';')
                .filter { it.isNotBlank() && !it.startsWith("keyIdentity=") }
                .toMutableList()
            fields += "keyIdentity=$state"
            return CacheDiagnostics.sanitizeIdentityDetail(fields.joinToString(";"))
        }

        /** Alias for [label], named for the usage-row field it fills. */
        val firstDiff: String get() = label
        internal var committed: Boolean = false
    }

    /**
     * Computes the firstDiff label for the request about to be sent
     * without recording it. Read-only: no slot, request count, last
     * diff, or persisted snapshot moves, and preparing twice against
     * the same state yields the same label. [kind] is the cache class
     * slot: "main" (also code/chat turns, which share the session
     * prefix) or "keepalive", which diffs against the committed main
     * snapshot without overwriting it. [changeLabel] is one of
     * CacheDiagnostics.CHANGE_LABELS when the caller knows early history
     * was rewritten on purpose; it wraps the underlying diff instead of
     * replacing it. [supersede] re-describes the previous record of the
     * same request, diffing against the request before it. [hashes]
     * carries the params/key/strip hashes from
     * PromptCachePolicy.diagnosticHashes; omit it and those components
     * stay unknown and suppressed.
     */
    fun prepare(
        sessionId: String,
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
        kind: String = "main",
        changeLabel: String? = null,
        supersede: Boolean = false,
        hashes: CacheDiagnostics.RequestHashes = CacheDiagnostics.RequestHashes(),
        identityInputs: RequestIdentity = RequestIdentity(),
    ): Pending {
        // Always computed so the label can persist on the usage row in
        // release builds; only the log line stays DEBUG-gated. Hashes and
        // counts only, and the label is sanitized before it can persist.
        val label = changeLabel
            ?.split("+")
            ?.filter { CacheDiagnostics.isChangeLabel(it) }
            ?.distinct()
            ?.joinToString("+")
            ?.takeIf { it.isNotEmpty() }
        val key = slotKey(sessionId, kind)
        val isKeepalive = key.endsWith("\u0000keepalive")
        val isCompaction = key.endsWith("\u0000compaction")
        val current = snapshot(systemPrompt, tools, messages, identity, hashes, identityInputs)
        val sessionHash = hash(sessionId)
        // Load this session's persisted snapshot on demand, outside the
        // slot lock: after a restart or update it is the only proof of
        // what prefix was last sent, and it must be found even when the
        // session was not among the most recent in memory.
        val persistedSnapshot = loadPersisted(sessionHash)
        // Iterate instead of get(): the access-ordered maps would
        // otherwise reorder on a read, and prepare must not mutate.
        val (slot, mainSlot) = synchronized(slots) {
            val own = slots.entries.firstOrNull { it.key == key }?.value
            val main = slots.entries
                .firstOrNull { it.key == slotKey(sessionId, "main") }?.value
            own to main
        }
        val baseline: Snapshot?
        val firstBaseline: Snapshot?
        val previous: Snapshot?
        when {
            isKeepalive || isCompaction -> {
                // Diff against the main prefix the ping is meant to keep
                // warm, committed main only: an uncommitted main Pending
                // is not a baseline, and the ping never becomes one.
                // A compaction summary likewise identities against the
                // last main baseline, never against a previous summary:
                // warm means replaying the main prefix, so that is the
                // only comparison that can prove it. Callers prepare
                // compaction identity read-only and never commit it, so
                // the summary cannot become the next baseline either.
                baseline = mainSlot?.current ?: persistedSnapshot
                firstBaseline = persistedSnapshot
                previous = slot?.current
            }
            supersede && slot != null -> {
                baseline = slot.previous
                firstBaseline = slot.firstBaseline
                previous = slot.previous
            }
            else -> {
                baseline = slot?.current
                firstBaseline = if (slot == null) persistedSnapshot else slot.firstBaseline
                previous = baseline
            }
        }
        val rawDiff = when {
            baseline != null -> {
                val underlying = firstDiffComponents(baseline, current, messages)
                    .ifEmpty { listOf("none") }
                // A known rewrite wraps the generic diff; a stable,
                // append-only, or params/key/strip-only prefix stays
                // truthful even if the caller expected a rewrite that
                // did not reach the stable history.
                val change = label?.takeIf { underlying.any(::isLabelWorthy) }
                if (baseline.identityHash.isNotBlank() &&
                    current.identityHash.isNotBlank() &&
                    baseline.identityHash != current.identityHash) {
                    composeLabel("firstRequestProviderSwitch", change, underlying)
                } else {
                    composeLabel(null, change, underlying)
                }
            }
            else -> {
                // A known rewrite (compaction fold, hygiene batch) is
                // still the truth when no snapshot survived the restart,
                // and it now sits beside the firstRequest wrapper and
                // any diff against the persisted snapshot instead of
                // hiding either behind a generic restart label.
                val computed = firstRequestLabel(firstBaseline, current, messages)
                val components = CacheDiagnostics.firstDiffComponents(computed)
                // Superseding the first record re-describes that same
                // request: compaction may have removed every assistant
                // message, so recomputing would rename a restart with
                // prior history a new chat. Keep the original wrapper,
                // keep the underlying diff against the persisted base.
                val wrapper = if (supersede) slot?.firstLabel ?: components.firstOrNull()
                    else components.firstOrNull()
                val underlying = components.drop(1)
                if (label != null && (wrapper == "firstRequestNoSnapshot" ||
                        wrapper == "firstRequestNewChat" ||
                        underlying.any(::isLabelWorthy))) {
                    composeLabel(wrapper, label, underlying)
                } else {
                    composeLabel(wrapper, null, underlying)
                }
            }
        }
        // Duplicate Responses item ids in stored state are deduped on the
        // wire. Name that as a changed component with count and first
        // duplicate message index; the prefix before it is unchanged.
        val dedupe = com.androidharness.app.llm.ResponsesInputDedupe.diagnostic(messages)
        val dedupeLabel = if (dedupe.duplicateCount > 0)
            "responsesDedupe(${dedupe.duplicateCount},${dedupe.firstDuplicateMessageIndex})" else null
        val sanitized = CacheDiagnostics.sanitizeFirstDiff(
            listOfNotNull(rawDiff, dedupeLabel).joinToString("+")) ?: rawDiff
        val identityExtra = listOfNotNull(
            identityInputs.extraDetail,
            dedupeLabel?.let {
                "responsesDedupe=${dedupe.duplicateCount}->${dedupe.firstDuplicateMessageIndex}"
            },
        ).joinToString(";").takeIf(String::isNotBlank)
        val identityDetail = identityDetail(baseline ?: firstBaseline, current, identityExtra, requestClass = kind)
        val pendingFirstLabel = slot?.firstLabel
            ?: CacheDiagnostics.firstDiffComponents(sanitized).firstOrNull()
                ?.takeIf { it in CacheDiagnostics.FIRST_REQUEST_LABELS }
        // Capture the debug line's inputs now; the request number is
        // only known at commit, and the caller's message list may move.
        val logLine: (Int) -> String? = if (!enabled()) {
            { null }
        } else {
            val stable = messages.count { !it.ephemeral }
            // Ephemeral tail and reasoning-state diagnostics: sizes and
            // hashes only. The tail is excluded from the snapshot, so
            // without this a growing volatile tail is invisible when a
            // hit rate drops; reasoning presence/digest shows whether
            // replayed thinking state changed between requests.
            val tail = messages.withIndex().filter { it.value.ephemeral }
            val tailChars = tail.sumOf { it.value.text.length }
            val tailHash = if (tail.isEmpty()) "-" else hash(tail.joinToString("\u0000") { "${messages.size - 1 - it.index}:${it.value.role}:${it.value.text}" })
            val reasoning = messages.filter {
                it.thinking.isNotEmpty() || it.generation.state?.items?.isNotEmpty() == true
            }
            val reasoningHash = if (reasoning.isEmpty()) "-" else hash(
                reasoning.joinToString("\u0000") { message ->
                    message.thinking.length.toString() + ":" +
                        (message.generation.state?.items?.joinToString(",") { it.toString() } ?: "")
                },
            )
            val slotName = key.substringAfter('\u0000')
            val sessionPrefix = sessionId.take(8)
            val sectionCount = current.sections.size
            val toolCount = tools.size
            { req ->
                "session=$sessionPrefix kind=$slotName req=$req " +
                    "sections=$sectionCount tools=$toolCount msgs=$stable firstDiff=$sanitized " +
                    "tailMsgs=${tail.size} tailChars=$tailChars tailHash=$tailHash " +
                    "reasoningMsgs=${reasoning.size} reasoningHash=$reasoningHash"
            }
        }
        return Pending(
            label = sanitized,
            key = key,
            sessionHash = sessionHash,
            current = current,
            previous = previous,
            firstBaseline = firstBaseline,
            supersede = supersede && slot != null && !isKeepalive && !isCompaction,
            isMain = key == slotKey(sessionId, "main"),
            firstLabel = pendingFirstLabel,
            logLine = logLine,
            identityDetail = identityDetail,
            exactGate = exactGate(baseline ?: firstBaseline, current),
            previousKeyIdentityHash = (baseline ?: firstBaseline)?.keyIdentityHash.orEmpty(),
            previousKeySlot = (baseline ?: firstBaseline)?.keySlot ?: -1,
        )
    }

    /**
     * Records a prepared request as sent and returns its label.
     * Idempotent: committing the same [Pending] again returns the same
     * label and advances nothing, so a retry of the commit itself can
     * never double-count the request or roll the slot back over a newer
     * request. Only the main slot persists; keepalive, subagent,
     * compaction, and every other class must not overwrite the main
     * snapshot a restarted process will diff its first main request
     * against, and a keepalive commit touches only its own slot, count,
     * and last diff.
     */
    fun commit(pending: Pending): String {
        var requestNumber = 1
        var persistMain = false
        synchronized(slots) {
            if (pending.committed) return pending.label
            pending.committed = true
            slots[pending.key] = Slot(pending.current, pending.previous, pending.firstBaseline, pending.firstLabel)
            requestNumber = if (pending.supersede) {
                requestCounts[pending.key] ?: 1
            } else {
                requestCounts.merge(pending.key, 1, Int::plus) ?: 1
            }
            lastDiffs[pending.key] = pending.label
            persistMain = pending.isMain
            if (persistMain) {
                persisted[pending.sessionHash] = pending.current
                diskChecked += pending.sessionHash
            }
        }
        if (persistMain) writePersisted(pending.sessionHash, pending.current)
        pending.logLine(requestNumber)?.let { Log.d(TAG, it) }
        return pending.label
    }

    /**
     * Records the request about to be sent and returns the sanitized
     * firstDiff label for its usage row: commit(prepare(...)) for
     * callers that send immediately and need no two-phase split.
     */
    fun record(
        sessionId: String,
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
        kind: String = "main",
        changeLabel: String? = null,
        supersede: Boolean = false,
        hashes: CacheDiagnostics.RequestHashes = CacheDiagnostics.RequestHashes(),
        identityInputs: RequestIdentity = RequestIdentity(),
    ): String = commit(
        prepare(sessionId, systemPrompt, tools, messages, identity, kind,
            changeLabel, supersede, hashes, identityInputs),
    )

    /**
     * Stamps the key identity that actually served the last main request.
     * Only a hash of the saved-key id and its enabled slot persist. This
     * lets the next restart prove same versus changed account/key scope
     * instead of guessing from the starter key.
     */
    fun recordSuccessfulKey(sessionId: String, keyId: String?, keySlot: Int?) {
        if (keyId.isNullOrBlank() && keySlot == null) return
        val key = slotKey(sessionId, "main")
        val sessionHash = hash(sessionId)
        var updated: Snapshot? = null
        synchronized(slots) {
            val slot = slots.entries.firstOrNull { it.key == key }?.value
            val base = slot?.current ?: loadPersisted(sessionHash) ?: return
            updated = base.copy(
                keyIdentityHash = keyId?.takeIf { it.isNotBlank() }
                    ?.let { keyIdentityHash(it) } ?: base.keyIdentityHash,
                keyIdentityHashFull = keyId?.takeIf { it.isNotBlank() }
                    ?.let { keyIdentityHashFull(it) } ?: base.keyIdentityHashFull,
                keySlot = keySlot ?: base.keySlot,
                sentAt = if (base.sentAt > 0) base.sentAt else System.currentTimeMillis(),
            )
            if (slot != null) slots[key] = slot.copy(current = updated!!)
            persisted[sessionHash] = updated!!
            diskChecked += sessionHash
        }
        updated?.let { writePersisted(sessionHash, it) }
    }

    /**
     * Last counted main input for [sessionId], persisted in a sidecar so
     * the first estimate of a new run anchors to the provider count
     * instead of plain chars-per-token. Without it a restart or a new
     * turn estimated from scratch and could cross the compaction
     * trigger while the provider last counted far below it. Numbers
     * and the model key only, no prompt text.
     */
    data class StoredAnchor(val modelKey: String, val inputTokens: Int,
        val chars: Long, val imageTokens: Int)

    private fun anchorFile(sessionHash: String): File? =
        storeDir?.let { File(it, "$sessionHash.anchor") }

    fun recordAnchor(sessionId: String, modelKey: String, inputTokens: Int,
                     chars: Long, imageTokens: Int) {
        if (inputTokens <= 0 || chars <= 0) return
        val file = anchorFile(hash(sessionId)) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(listOf(modelKey.replace(Regex("[\\t\\n]"), " "),
                inputTokens.toString(), chars.toString(),
                imageTokens.toString()).joinToString("\t"))
            if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
        }
    }

    fun storedAnchor(sessionId: String, modelKey: String): StoredAnchor? {
        val file = anchorFile(hash(sessionId)) ?: return null
        val parts = runCatching { file.readText().split("\t") }.getOrNull() ?: return null
        if (parts.size != 4 || parts[0] != modelKey) return null
        val input = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val chars = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        return StoredAnchor(modelKey, input, chars, parts[3].toIntOrNull() ?: 0)
    }

    fun recordUsage(sessionId: String, cachedTokens: Int, inputTokens: Int, kind: String = "main") {
        if (!enabled()) return
        val req = requestCounts[slotKey(sessionId, kind)] ?: return
        val pct = if (inputTokens > 0) cachedTokens * 100 / inputTokens else -1
        Log.d(TAG, "session=${sessionId.take(8)} req=$req usage cached=$cachedTokens input=$inputTokens hit=$pct%")
    }

    fun clearSession(sessionId: String) {
        synchronized(slots) { slots.keys.removeIf { it.startsWith(sessionId + "\u0000") } }
        requestCounts.keys.removeIf { it.startsWith(sessionId + "\u0000") }
        lastDiffs.keys.removeIf { it.startsWith(sessionId + "\u0000") }
        val sessionHash = hash(sessionId)
        persisted.remove(sessionHash)
        diskChecked.remove(sessionHash)
        runCatching { persistedFile(sessionHash)?.delete() }
        runCatching { evictedFile(sessionHash)?.delete() }
        runCatching { anchorFile(sessionHash)?.delete() }
    }

    /**
     * Change label for a ContextHygiene stepped batch, from the working
     * list before and after shrinkToolResults. Null when the batch did
     * not rewrite early history, so the caller passes no label and the
     * diff stays append or none. Tool truncation and image eviction
     * are both named when one batch does both.
     * Batch sizes are ContextHygiene's business, not this label's.
     */
    fun hygieneChangeLabel(before: List<ChatMessage>, after: List<ChatMessage>): String? {
        // Compare the shared prefix: a batch that also drops messages
        // still shrank/evicted within it, and bailing on size hid the
        // label exactly when the rewrite was deepest.
        var shrink = false
        var imageEvicted = false
        for (i in 0 until minOf(before.size, after.size)) {
            val old = before[i]
            val new = after[i]
            if (old.ephemeral || new.ephemeral) continue
            if (old.role == Role.TOOL && new.text.length < old.text.length) shrink = true
            if (new.imageData.size < old.imageData.size) imageEvicted = true
        }
        // Naming only shrink hid the image batch when it was the
        // first divergence in the same pass.
        return listOfNotNull(
            if (shrink) "shrink" else null,
            if (imageEvicted) "imageEvicted" else null,
        ).joinToString("+").ifEmpty { null }
    }

    internal fun snapshot(
        systemPrompt: String,
        tools: List<ToolSchema>,
        messages: List<ChatMessage>,
        identity: String = "",
        hashes: CacheDiagnostics.RequestHashes = CacheDiagnostics.RequestHashes(),
        identityInputs: RequestIdentity = RequestIdentity(),
        sentAt: Long = System.currentTimeMillis(),
        appVersionCode: Int = currentVersionCode,
    ): Snapshot {
        // Wire order, names included: diagnostic hash, see class doc.
        // Full 64-hex digests are computed once; every truncated
        // hash below is the prefix of its full form, so existing
        // truncated comparisons keep their exact values.
        val toolHashesFull = tools.map { tool ->
            hashFull(buildString {
                field(tool.name); field(tool.description)
                // The wire deep-sorts schema keys (CanonicalRequestOrder),
                // so hash the sorted form: a reload that only permutes
                // schema key order is the same wire bytes and must not
                // read tools=changed.
                field(
                    com.androidharness.app.llm.CanonicalRequestOrder
                        .deepSort(tool.parametersJson).toString(),
                )
            })
        }
        val toolHashes = toolHashesFull.map { it.take(16) }
        // Same tools hashed the pre-4.1-74 way (stored key order), so
        // a legacy snapshot/record proves same across the boundary.
        val legacyToolHashes = tools.map { tool ->
            hash(buildString {
                field(tool.name); field(tool.description)
                field(tool.parametersJson.toString())
            })
        }
        val tail = messages.withIndex().filter { it.value.ephemeral }
        val identityParts = canonicalIdentity(identity).split("|", limit = 3)
        val responsesWire = identityParts.getOrNull(0) == "OPENAI_RESPONSES"
        val stableMessages = messages.filterNot { it.ephemeral }
        val messageHashesFull = stableMessages.map {
            if (responsesWire && it.role == Role.TOOL) responsesToolHashFull(it)
            else messageHashFull(it)
        }
        val wireMessageHashesFull = stableMessages.map {
            if (responsesWire && it.role == Role.TOOL) responsesToolHashFull(it)
            else wireMessageHashFull(it)
        }
        fun bounded(value: String): String =
            value.takeIf { it.matches(Regex("[0-9a-f]{16,64}")) }.orEmpty()
        fun boundedFull(value: String, truncated: String): String =
            value.takeIf {
                it.matches(Regex("[0-9a-f]{64}")) &&
                    (truncated.isEmpty() || it.startsWith(truncated))
            }.orEmpty()
        val headersHash = bounded(identityInputs.headersHash)
        val headersOrderHash = bounded(identityInputs.headersOrderHash)
        val keyIdentityHash = bounded(identityInputs.keyIdentityHash)
        // Bounded hex only: a caller that handed over a raw key or
        // session id by mistake stores unknown, never the raw value.
        // Identity-input safety hash wins; diagnosticHashes
        // carries the same value, so a caller that supplied
        // only hashes still proves safety same/changed.
        val requestHashes = hashes.sanitized().let { sanitized ->
            val identitySafety = bounded(identityInputs.safetyHash)
            val identitySafetyFull = boundedFull(
                identityInputs.safetyHashFull, identitySafety)
            if (identitySafety.isNotEmpty()) sanitized.copy(
                safetyHash = identitySafety,
                safetyHashFull = identitySafetyFull.ifEmpty {
                    sanitized.safetyHashFull.takeIf {
                        it.startsWith(identitySafety)
                    }.orEmpty()
                },
            ) else sanitized
        }
        val systemHashFull = hashFull(systemPrompt)
        val toolsHashFull = hashFull(toolHashes.joinToString(","))
        val historyHashFull = hashFull(messageHashesFull.joinToString(","))
        val wireHistoryHashFull = hashFull(wireMessageHashesFull.joinToString(","))
        val identityHashFull =
            if (identity.isBlank()) "" else hashFull(canonicalIdentity(identity))
        // Offset from the end captures tail placement without making
        // every append look moved: a tail that stays after the stable
        // history keeps the same offsets as history grows.
        val tailHashFull = if (tail.isEmpty()) hashFull("") else hashFull(
            tail.joinToString("\u0000") { (index, message) ->
                "${messages.size - 1 - index}:${message.role.name}:${message.text}"
            })
        val headersHashFull = boundedFull(identityInputs.headersHashFull, headersHash)
        val headersOrderHashFull =
            boundedFull(identityInputs.headersOrderHashFull, headersOrderHash)
        val keyIdentityHashFull =
            boundedFull(identityInputs.keyIdentityHashFull, keyIdentityHash)
        val wireHashFull = identityParts.getOrNull(0)?.takeIf { it.isNotBlank() }
            ?.let(::hashFull).orEmpty()
        val endpointHashFull = identityParts.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?.let(::hashFull).orEmpty()
        val modelHashFull = identityParts.getOrNull(2)?.takeIf { it.isNotBlank() }
            ?.let(::hashFull).orEmpty()
        val aggregateHashFull = aggregateFull(
            systemHashFull, toolsHashFull, messageHashesFull,
            wireMessageHashesFull, identityHashFull, wireHashFull,
            endpointHashFull, modelHashFull, headersHashFull,
            headersOrderHashFull, keyIdentityHashFull, requestHashes,
        )
        return Snapshot(
            sections = splitSections(systemPrompt).map { (h, body) -> h to hash(body) },
            toolsHash = toolsHashFull.take(16),
            messageHashes = messageHashesFull.map { it.take(16) },
            identityHash = identityHashFull.take(16),
            systemHash = systemHashFull.take(16),
            toolHashes = toolHashes,
            requestHashes = requestHashes,
            evictedImageKeys = ContextHygiene.evictedImageKeys(messages).toList(),
            truncatedToolKeys = ContextHygiene.truncatedToolKeys(messages).toList(),
            sentAt = sentAt,
            appVersionCode = appVersionCode,
            tailHash = tailHashFull.take(16),
            tailCount = tail.size,
            tailChars = tail.sumOf { it.value.text.length },
            headersHash = headersHash,
            retentionSent = when (identityInputs.retentionSent) {
                true -> 1
                false -> 0
                null -> -1
            },
            stripLevel = identityInputs.stripLevel.coerceIn(-1, 3),
            keyIdentityHash = keyIdentityHash,
            keySlot = identityInputs.keySlot,
            wireHash = wireHashFull.take(16),
            endpointHash = endpointHashFull.take(16),
            modelHash = modelHashFull.take(16),
            wireMessageHashes = wireMessageHashesFull.map { it.take(16) },
            legacyToolHashes = legacyToolHashes,
            legacyToolsHash = hash(legacyToolHashes.joinToString(",")),
            legacyWireMessageHashes = stableMessages
                .map { wireMessageHash(it, legacy = true) },
            legacyMessageHashes = stableMessages.map { messageHash(it) },
            messageMeta = stableMessages.map { messageMeta(it) },
            prefixFloorChars = systemPrompt.length +
                tools.sumOf { it.name.length + it.description.length + it.parametersJson.toString().length },
            headersOrderHash = headersOrderHash,
            metadataUserIdSent = when (identityInputs.metadataUserIdSent) {
                true -> 1
                false -> 0
                null -> -1
            },
            systemHashFull = systemHashFull,
            toolsHashFull = toolsHashFull,
            toolHashesFull = toolHashesFull,
            messageHashesFull = messageHashesFull,
            wireMessageHashesFull = wireMessageHashesFull,
            historyHashFull = historyHashFull,
            wireHistoryHashFull = wireHistoryHashFull,
            identityHashFull = identityHashFull,
            tailHashFull = tailHashFull,
            headersHashFull = headersHashFull,
            headersOrderHashFull = headersOrderHashFull,
            keyIdentityHashFull = keyIdentityHashFull,
            wireHashFull = wireHashFull,
            endpointHashFull = endpointHashFull,
            modelHashFull = modelHashFull,
            aggregateHashFull = aggregateHashFull,
        )
    }

    /**
     * Aggregate full hash over every gated component plus the given
     * stable-history prefix. Length-prefixed fields, so no component
     * boundary can alias another. Blank components hash as blank:
     * the aggregate is only compared when every component is present
     * on both sides (see [exactGate]).
     */
    internal fun aggregateFull(
        systemHashFull: String,
        toolsHashFull: String,
        messageHashesFull: List<String>,
        wireMessageHashesFull: List<String>,
        identityHashFull: String,
        wireHashFull: String,
        endpointHashFull: String,
        modelHashFull: String,
        headersHashFull: String,
        headersOrderHashFull: String,
        keyIdentityHashFull: String,
        requestHashes: CacheDiagnostics.RequestHashes,
    ): String = hashFull(buildString {
        field("ah2-request-aggregate-v1")
        field(systemHashFull); field(toolsHashFull)
        field(messageHashesFull.size.toString())
        messageHashesFull.forEach { field(it) }
        field(wireMessageHashesFull.size.toString())
        wireMessageHashesFull.forEach { field(it) }
        field(identityHashFull); field(wireHashFull)
        field(endpointHashFull); field(modelHashFull)
        field(headersHashFull); field(headersOrderHashFull)
        field(keyIdentityHashFull)
        field(requestHashes.paramsNormalizedHashFull)
        field(requestHashes.keyHashFull); field(requestHashes.stripHashFull)
        field(requestHashes.safetyHashFull)
        field(requestHashes.fieldOrderHashFull)
        field(requestHashes.metadataUserIdHashFull)
    })

    /** Prefix aggregate of [snapshot] over its first [historyCount] stable messages. */
    internal fun prefixAggregateFull(snapshot: Snapshot, historyCount: Int): String =
        aggregateFull(
            snapshot.systemHashFull, snapshot.toolsHashFull,
            snapshot.messageHashesFull.take(historyCount),
            snapshot.wireMessageHashesFull.take(historyCount),
            snapshot.identityHashFull, snapshot.wireHashFull,
            snapshot.endpointHashFull, snapshot.modelHashFull,
            snapshot.headersHashFull, snapshot.headersOrderHashFull,
            snapshot.keyIdentityHashFull, snapshot.requestHashes,
        )

    /** Exact-gate verdict versus a baseline snapshot. */
    data class ExactGate(
        /** True only when every gated component proved full-hash equality. */
        val exact: Boolean,
        /** Gate component names proven changed (firstDiff vocabulary). */
        val changed: List<String>,
        /** Gate component names that could not be proven either way. */
        val unknown: List<String>,
        val baselinePresent: Boolean,
    )

    /**
     * Exact identity gate versus the last main baseline. Exact
     * requires full 64-hex equality of system, tools, the stable
     * history prefix (per-message and wire forms; appends after the
     * baseline, like a compaction instruction, do not break it),
     * routing/cache key, wire, endpoint, model, headers and their
     * order, strip, safety, field order, metadata user id, and
     * normalized params, plus the prefix aggregate over all of
     * them. The account key identity gates whenever either side
     * recorded it; when neither side did (single-key providers
     * never emit a key selection) it is named unknown in identity
     * detail but does not by itself block exact, because the
     * cache-key hash above is the key proof available. A missing
     * baseline or any missing full hash is unknown, never exact:
     * truncated-hash equality is not proof.
     */
    internal fun exactGate(previous: Snapshot?, current: Snapshot): ExactGate {
        if (previous == null) {
            return ExactGate(false, emptyList(), listOf("baseline"), false)
        }
        val changed = mutableListOf<String>()
        val unknown = mutableListOf<String>()
        fun component(name: String, label: String, before: String, after: String) {
            when {
                before.isBlank() || after.isBlank() -> unknown += name
                before != after -> changed += label
            }
        }
        component("system", "system", previous.systemHashFull, current.systemHashFull)
        // Tools: per-tool full list when both sides have it (binds
        // every schema byte), else the aggregate full hash.
        if (previous.toolHashesFull.isNotEmpty() && current.toolHashesFull.isNotEmpty()) {
            if (previous.toolHashesFull != current.toolHashesFull) changed += "tools"
        } else {
            component("tools", "tools", previous.toolsHashFull, current.toolsHashFull)
        }
        fun history(name: String, before: List<String>, after: List<String>) {
            when {
                before.isEmpty() || after.isEmpty() -> unknown += name
                after.size < before.size -> changed += "history"
                else -> {
                    val index = before.indices.firstOrNull { before[it] != after[it] }
                    if (index != null) changed += "msg[$index]"
                }
            }
        }
        history("history", previous.messageHashesFull, current.messageHashesFull)
        history("wireHistory", previous.wireMessageHashesFull, current.wireMessageHashesFull)
        component("routing", "key", previous.keyHashFull, current.keyHashFull)
        component("wire", "wire", previous.wireHashFull, current.wireHashFull)
        component("endpoint", "endpoint", previous.endpointHashFull, current.endpointHashFull)
        component("model", "model", previous.modelHashFull, current.modelHashFull)
        component("headers", "headers", previous.headersHashFull, current.headersHashFull)
        component("headersOrder", "headersOrder",
            previous.headersOrderHashFull, current.headersOrderHashFull)
        component("strip", "strip", previous.stripHashFull, current.stripHashFull)
        if (previous.stripLevel >= 0 && current.stripLevel >= 0 &&
            previous.stripLevel != current.stripLevel && "strip" !in changed) {
            changed += "strip"
        }
        component("safety", "safety", previous.safetyHashFull, current.safetyHashFull)
        component("fieldOrder", "fieldOrder",
            previous.fieldOrderHashFull, current.fieldOrderHashFull)
        component("metadataUserId", "metadataUserId",
            previous.metadataUserIdHashFull, current.metadataUserIdHashFull)
        component("params", "params",
            previous.paramsNormalizedHashFull, current.paramsNormalizedHashFull)
        when {
            previous.keyIdentityHashFull.isBlank() &&
                current.keyIdentityHashFull.isBlank() -> Unit
            previous.keyIdentityHashFull.isBlank() ||
                current.keyIdentityHashFull.isBlank() -> unknown += "keyIdentity"
            previous.keyIdentityHashFull != current.keyIdentityHashFull ->
                changed += "keyIdentity"
        }
        // Aggregate over the baseline history prefix: the single
        // equality that binds every component above together. Only
        // compared when nothing is unknown, since a blank component
        // hashes as blank and would invent an aggregate change.
        if (changed.isEmpty() && unknown.isEmpty()) {
            val before = prefixAggregateFull(previous, previous.messageHashesFull.size)
            val after = prefixAggregateFull(current, previous.messageHashesFull.size)
            if (before != after) changed += "aggregate"
        }
        return ExactGate(
            exact = changed.isEmpty() && unknown.isEmpty(),
            changed = changed.distinct(),
            unknown = unknown.distinct(),
            baselinePresent = true,
        )
    }

    /** Hash of a saved-key id, matching snapshot storage. */
    internal fun keyIdentityHash(keyId: String): String =
        keyIdentityHashFull(keyId).take(16)

    /** Full 64-hex [keyIdentityHash]. */
    internal fun keyIdentityHashFull(keyId: String): String =
        hashFull("key-id\u0000$keyId")

    /**
     * Exact Responses TOOL wire fields: function_call_output carries
     * call_id (null serialized as empty) and output text; attached
     * images add a label naming tool_call_id/tool plus mime/base64.
     * isError, thinking, generation state, toolCalls, and image-ref
     * metadata never reach this wire, so flipping them (the msg328
     * wireStateChanged case) must not read as a prefix mutation.
     */
    private fun responsesToolHash(m: ChatMessage): String =
        responsesToolHashFull(m).take(16)

    private fun responsesToolHashFull(m: ChatMessage): String = hashFull(buildString {
        field(m.role.name)
        field(m.text)
        field(m.toolCallId.orEmpty())
        if (m.imageData.isNotEmpty()) field(m.toolName)
        field(m.imageData.size.toString())
        for (data in m.imageData) {
            field(data.mime)
            field(hash(data.base64))
        }
    })

    /** Bounded subtype hashes so a same-length mutation names its field. */
    private fun messageMeta(m: ChatMessage): String {
        val state = m.generation.state
        val generation = hash(buildString {
            field(state?.providerId); field(state?.endpointHash)
            field(state?.model); field(state?.format); field(state?.contentDigest)
            state?.items?.forEach {
                field(hash(com.androidharness.app.llm.CanonicalRequestOrder.deepSort(it).toString()))
            }
            for (call in m.toolCalls) {
                field(call.id); field(call.name); field(call.argumentsJson)
                field(call.responseProviderId)
                call.responseReasoning.forEach {
                    field(hash(com.androidharness.app.llm.CanonicalRequestOrder.deepSort(it).toString()))
                }
            }
        })
        val images = hash(buildString {
            for (image in m.images) {
                field(image.name); field(image.mime); field(image.imageId)
                field(image.caption); field(image.width?.toString())
                field(image.height?.toString()); field(image.bytes?.toString())
                field(image.sourceUrl)
            }
            for (data in m.imageData) {
                field(data.mime); field(hash(data.base64))
            }
        })
        return listOf(
            m.role.name, m.text.length.toString(), m.images.size.toString(),
            m.imageData.size.toString(), m.toolCalls.size.toString(),
            hash(m.text), hash(m.toolCallId ?: "<null>"), hash(m.toolName ?: "<null>"),
            if (m.isError) "1" else "0", hash(m.thinking), generation, images,
        ).joinToString(":")
    }

    /**
     * Every wire-relevant message field, length-prefixed so field
     * boundaries cannot collide. Thinking contributes presence only: its
     * text is not replayed on every wire, but a message gaining or
     * losing a thinking block is a different prefix element. Image bytes
     * contribute mime, base64 length, and a hash of the data, so an
     * evicted or swapped image diffs even when the text is unchanged.
     */
    private fun messageHash(m: ChatMessage): String = messageHashFull(m).take(16)

    private fun messageHashFull(m: ChatMessage): String {
        // Incremental digest over the same length-prefixed field bytes the
        // old buildString produced, without copying every message text,
        // tool argument, and image into a second giant string per request.
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(value: String?) {
            digest.update("${value?.length ?: -1}:".toByteArray(Charsets.UTF_8))
            if (value != null) digest.updateUtf8(value)
            digest.update(';'.code.toByte())
        }
        field(m.role.name)
        field(m.ephemeral.toString())
        field(m.text)
        field(m.toolCallId)
        field(m.toolName)
        field(m.isError.toString())
        field(m.thinking.isNotEmpty().toString())
        field(m.toolCalls.size.toString())
        for (call in m.toolCalls) {
            field(call.id); field(call.name); field(call.argumentsJson)
        }
        field(m.images.size.toString())
        for (image in m.images) {
            field(image.name); field(image.mime); field(image.imageId)
            field(image.caption); field(image.width?.toString())
            field(image.height?.toString()); field(image.bytes?.toString())
            field(image.sourceUrl)
        }
        field(m.imageData.size.toString())
        for (data in m.imageData) {
            field(data.mime)
            field(data.base64.length.toString())
            field(hash(data.base64))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * [messageHash] plus the opaque replay state some wires resend:
     * provider message state and per-tool response reasoning. Hashes only;
     * the state itself never enters the snapshot.
     */
    internal fun wireMessageHash(m: ChatMessage, legacy: Boolean = false): String =
        wireMessageHashFull(m, legacy).take(16)

    internal fun wireMessageHashFull(m: ChatMessage, legacy: Boolean = false): String {
        val state = m.generation.state
        return hashFull(buildString {
            field(messageHash(m))
            field(hash(m.thinking))
            field(state?.providerId)
            field(state?.endpointHash)
            field(state?.model)
            field(state?.format)
            field(state?.contentDigest)
            field(state?.items?.size?.toString())
            // Deep-sorted: replayed reasoning state re-parsed from the
            // DB may permute object keys without changing semantics;
            // hash the canonical form the wire comparison cares about.
            state?.items?.forEach {
                field(hash(if (legacy) it.toString() else
                    com.androidharness.app.llm.CanonicalRequestOrder.deepSort(it).toString()))
            }
            for (call in m.toolCalls) {
                field(call.responseProviderId)
                field(call.responseReasoning.size.toString())
                call.responseReasoning.forEach {
                    field(hash(if (legacy) it.toString() else
                        com.androidharness.app.llm.CanonicalRequestOrder.deepSort(it).toString()))
                }
            }
        })
    }

    private fun StringBuilder.field(value: String?) {
        append(value?.length ?: -1).append(':')
        if (value != null) append(value)
        append(';')
    }

    /** Feeds [value] as UTF-8 in chunks, never splitting a surrogate pair. */
    private fun MessageDigest.updateUtf8(value: String) {
        var start = 0
        while (start < value.length) {
            var end = minOf(start + 8192, value.length)
            if (end < value.length && value[end - 1].isHighSurrogate()) end--
            update(value.substring(start, end).toByteArray(Charsets.UTF_8))
            start = end
        }
    }

    /**
     * Same tool list across the pre/post-4.1-74 hash-format boundary:
     * either side's current hash matching the other's legacy hash is
     * the same wire bytes (the wire deep-sorted all along).
     */
    internal fun toolsEquivalent(previous: Snapshot, current: Snapshot): Boolean =
        previous.toolsHash.isNotBlank() && current.toolsHash.isNotBlank() &&
            (previous.toolsHash == current.toolsHash ||
                previous.toolsHash == current.legacyToolsHash ||
                previous.legacyToolsHash == current.toolsHash)

    /** Recorded tools hash (either format) matches this candidate. */
    internal fun toolsHashMatches(recorded: String, candidate: Snapshot): Boolean =
        recorded.isNotBlank() &&
            (recorded == candidate.toolsHash || recorded == candidate.legacyToolsHash)

    /**
     * First [count] history hashes equivalent across hash formats:
     * each recorded hash matches the candidate's current or legacy
     * hash at the same index.
     */
    internal fun historyPrefixEquivalent(
        recorded: List<String>,
        candidate: List<String>,
        candidateLegacy: List<String>,
        count: Int = recorded.size,
    ): Boolean = candidate.size >= count && (0 until count).all { i ->
        recorded[i] == candidate[i] ||
            (i < candidateLegacy.size && recorded[i] == candidateLegacy[i])
    }

    /**
     * Exact same/changed/unknown proof for every wire identity component.
     * Unknown is explicit for legacy snapshots; it never reads as same.
     */
    internal fun identityDetail(
        previous: Snapshot?,
        current: Snapshot,
        extraDetail: String? = null,
        now: Long = System.currentTimeMillis(),
        requestClass: String = "main",
    ): String? {
        fun state(previousValue: String, currentValue: String): String = when {
            previous == null || previousValue.isBlank() || currentValue.isBlank() -> "unknown"
            previousValue == currentValue -> "same"
            else -> "changed"
        }
        // Field-order hash format versions differ in length: the
        // pre-alignment 16-hex hash signed whole request shape, the
        // current 24-hex hash signs ordering only. Comparing across
        // formats would invent fieldOrder=changed on the first
        // request after the update, so it reads unknown; same-format
        // hashes still prove same/changed exactly.
        fun fieldOrderState(): String {
            val previousValue = previous?.fieldOrderHash.orEmpty()
            val currentValue = current.fieldOrderHash
            return if (previousValue.isNotBlank() && currentValue.isNotBlank() &&
                previousValue.length != currentValue.length) "unknown"
            else state(previousValue, currentValue)
        }
        // Legacy snapshots have message hashes but no wire hashes; those
        // still prove append versus mutation exactly.
        val useWire = previous?.wireMessageHashes?.isNotEmpty() == true &&
            current.wireMessageHashes.isNotEmpty()
        val previousHistory = if (useWire) previous!!.wireMessageHashes
            else previous?.messageHashes.orEmpty()
        val currentHistory = if (useWire) current.wireMessageHashes else current.messageHashes
        val currentLegacyHistory = if (useWire) current.legacyWireMessageHashes
            else current.legacyMessageHashes
        val history = when {
            previous == null || previousHistory.isEmpty() || currentHistory.isEmpty() -> "unknown"
            previousHistory.size == currentHistory.size &&
                historyPrefixEquivalent(previousHistory, currentHistory, currentLegacyHistory) ->
                "same"
            currentHistory.size > previousHistory.size &&
                historyPrefixEquivalent(previousHistory, currentHistory, currentLegacyHistory) ->
                "append(+${currentHistory.size - previousHistory.size})"
            else -> "changed"
        }
        val mutation = run {
            if (previous == null) return@run null
            val overlap = minOf(previousHistory.size, currentHistory.size)
            val index = (0 until overlap).firstOrNull {
                previousHistory[it] != currentHistory[it] &&
                    !(it < currentLegacyHistory.size &&
                        previousHistory[it] == currentLegacyHistory[it])
            }
                ?: return@run null
            val before = previous.messageMeta.getOrNull(index)?.split(":")
            val after = current.messageMeta.getOrNull(index)?.split(":")
            val kind = when {
                before == null || after == null -> "legacyUnknown"
                before.getOrNull(0) != after.getOrNull(0) -> "roleChanged"
                before.getOrNull(2) != after.getOrNull(2) ||
                    before.getOrNull(3) != after.getOrNull(3) -> "imageBoundaryChanged"
                before.getOrNull(4) != after.getOrNull(4) -> "toolCallsChanged"
                // A TOOL result crossing the stale-truncation cap in
                // either direction names its source instead of reading
                // as an anonymous text edit: growth past the cap is a
                // DB reload resurrecting a dump the sent prefix had
                // truncated, shrink to the cap is the batch itself.
                before.getOrNull(0) == "TOOL" &&
                    (before.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE) <=
                        ContextHygiene.STALE_TOOL_CHARS &&
                    (after.getOrNull(1)?.toIntOrNull() ?: 0) >
                        ContextHygiene.STALE_TOOL_CHARS ->
                    "toolTruncationResurrected"
                before.getOrNull(0) == "TOOL" &&
                    (before.getOrNull(1)?.toIntOrNull() ?: 0) >
                        ContextHygiene.STALE_TOOL_CHARS &&
                    (after.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE) <=
                        ContextHygiene.STALE_TOOL_CHARS ->
                    "toolTruncated"
                before.getOrNull(1) != after.getOrNull(1) -> "textChanged"
                // Subtype hashes (meta fields 5+) name the exact field
                // behind a same-length wireStateChanged.
                before.getOrNull(5) != null && after.getOrNull(5) != null &&
                    before.getOrNull(5) != after.getOrNull(5) -> "toolTextChanged"
                before.getOrNull(6) != null && after.getOrNull(6) != null &&
                    before.getOrNull(6) != after.getOrNull(6) -> "toolCallIdChanged"
                before.getOrNull(11) != null && after.getOrNull(11) != null &&
                    before.getOrNull(11) != after.getOrNull(11) -> "imageStateChanged"
                before.getOrNull(7) != null && after.getOrNull(7) != null &&
                    before.getOrNull(7) != after.getOrNull(7) -> "toolNameChanged"
                before.getOrNull(8) != null && after.getOrNull(8) != null &&
                    before.getOrNull(8) != after.getOrNull(8) -> "toolErrorStateChanged"
                before.getOrNull(9) != null && after.getOrNull(9) != null &&
                    before.getOrNull(9) != after.getOrNull(9) -> "thinkingChanged"
                before.getOrNull(10) != null && after.getOrNull(10) != null &&
                    before.getOrNull(10) != after.getOrNull(10) -> "generationStateChanged"
                else -> "wireStateChanged"
            }
            val chars = if (before != null && after != null) {
                "${before.getOrNull(1) ?: "?"}->${after.getOrNull(1) ?: "?"}"
            } else "unknown"
            "msgMutation=$index:$kind:chars$chars:count${previousHistory.size}->${currentHistory.size}" +
                // Messages from the divergence to the previous tail:
                // 1 is the last sent message. A small distance bounds
                // the re-billed suffix to the recent tail (tool-result
                // finalization territory); a large one is a deep
                // rewrite. On device msg[312](TOOL) of 319 read as a
                // headline history change at 96.53% hit with no way
                // to tell tail-adjacent from deep.
                ";msgTailDistance=" +
                CacheDiagnostics.tailDistance(previousHistory.size, index) +
                ";tailAdjacentCandidate=" +
                if (CacheDiagnostics.isTailAdjacentCandidate(
                        index, previousHistory.size, currentHistory.size)) 1 else 0
        }
        val images = when {
            previous == null || previous.sentAt <= 0L -> "unknown"
            previous.evictedImageKeys == current.evictedImageKeys -> "same"
            else -> "changed"
        }
        val retention = when (current.retentionSent) {
            1 -> "sent"
            0 -> "notSent"
            else -> "unknown"
        }
        val metadataUserIdState = when {
            previous == null || previous.metadataUserIdSent < 0 ||
                current.metadataUserIdSent < 0 -> "unknown"
            previous.metadataUserIdSent == 0 &&
                current.metadataUserIdSent == 0 -> "notSent"
            previous.metadataUserIdSent != current.metadataUserIdSent -> "changed"
            else -> state(previous.metadataUserIdHash, current.metadataUserIdHash)
        }
        val fields = mutableListOf(
            "system=${state(previous?.systemHash.orEmpty(), current.systemHash)}",
            "tools=${if (previous != null && toolsEquivalent(previous, current)) "same"
                else state(previous?.toolsHash.orEmpty(), current.toolsHash)}",
            "history=$history",
            "tail=${state(previous?.tailHash.orEmpty(), current.tailHash)}",
            "images=$images",
            "params=${state(previous?.paramsHash.orEmpty(), current.paramsHash)}",
            "routingKey=${state(previous?.keyHash.orEmpty(), current.keyHash)}",
            "strip=${if (previous == null || previous.stripLevel < 0 || current.stripLevel < 0) {
                state(previous?.stripHash.orEmpty(), current.stripHash)
            } else if (previous.stripLevel == current.stripLevel) "same" else "changed"}",
            "wire=${state(previous?.wireHash.orEmpty(), current.wireHash)}",
            "endpoint=${state(previous?.endpointHash.orEmpty(), current.endpointHash)}",
            "model=${state(previous?.modelHash.orEmpty(), current.modelHash)}",
            "headers=${state(previous?.headersHash.orEmpty(), current.headersHash)}",
            "headersOrder=${state(previous?.headersOrderHash.orEmpty(), current.headersOrderHash)}",
            "safety=${state(previous?.safetyHash.orEmpty(), current.safetyHash)}",
            "fieldOrder=${fieldOrderState()}",
            "metadataUserId=$metadataUserIdState",
            "keyIdentity=${state(previous?.keyIdentityHash.orEmpty(), current.keyIdentityHash)}",
            "retention=$retention",
        )
        if (previous != null && previous.sentAt > 0L) {
            val idleMin = ((now - previous.sentAt).coerceAtLeast(0L) / 60_000L).toInt()
            fields += "idleMin=$idleMin"
            fields += "lastMainAgeMin=$idleMin"
            // Compact eviction-curve telemetry row: this request is
            // a return (or a ping), idle-since-last-touch is the
            // gap the cached prefix had to survive, and the usage
            // row beside this identity carries prefix/cached/output
            // tokens. Numbers/enums only, sanitizer-allowlisted.
            fields += "telemetryEvent=" +
                if (requestClass.equals("keepalive", ignoreCase = true)) "ping" else "return"
            fields += "idleSinceLastTouchMin=$idleMin"
            fields += "appVersionChanged=" + if (
                previous.appVersionCode > 0 && current.appVersionCode > 0 &&
                previous.appVersionCode != current.appVersionCode) 1 else 0
        }
        fields += "processAgeMin=${((now - processStartedAt).coerceAtLeast(0L) / 60_000L).toInt()}"
        if (previous != null && previous.appVersionCode > 0 && current.appVersionCode > 0) {
            fields += "appVersion=${previous.appVersionCode}->${current.appVersionCode}"
        }
        fields += "requestClass=" + requestClass.lowercase().take(32)
        if (current.prefixFloorChars > 0) fields += "prefixFloorChars=${current.prefixFloorChars}"
        // Earliest proven divergence wins, in wire order: system, then
        // tools, then history. A system/tools change with append-only
        // history is that change, never appendOnly and never provider
        // eviction. Routing, provider, and parameter changes are proven
        // local/config changes too, so they also outrank appendOnly.
        // appendOnly is a proof, not a default: it requires system and
        // tools proven same; a legacy snapshot that cannot prove them
        // reads legacyUnknown instead of inventing an append-only
        // prefix (and with it, provider blame).
        val toolsState = if (previous != null && toolsEquivalent(previous, current)) "same"
            else state(previous?.toolsHash.orEmpty(), current.toolsHash)
        val systemState = state(previous?.systemHash.orEmpty(), current.systemHash)
        val tailState = state(previous?.tailHash.orEmpty(), current.tailHash)
        // Safety identity is routing only: it used to also count as
        // paramsChanged, so a simultaneous params change was masked
        // behind routingChanged with no field naming it. The params
        // field itself still reads changed beside it.
        val routingChanged = listOf(
            state(previous?.keyHash.orEmpty(), current.keyHash),
            state(previous?.keyIdentityHash.orEmpty(), current.keyIdentityHash),
            state(previous?.safetyHash.orEmpty(), current.safetyHash),
            metadataUserIdState,
            if (previous == null || previous.stripLevel < 0 || current.stripLevel < 0) {
                state(previous?.stripHash.orEmpty(), current.stripHash)
            } else if (previous.stripLevel == current.stripLevel) "same" else "changed",
        ).any { it == "changed" }
        val providerChanged = listOf(
            state(previous?.endpointHash.orEmpty(), current.endpointHash),
            state(previous?.modelHash.orEmpty(), current.modelHash),
            state(previous?.wireHash.orEmpty(), current.wireHash),
        ).any { it == "changed" }
        val paramsChanged = listOf(
            state(previous?.paramsHash.orEmpty(), current.paramsHash),
            state(previous?.headersHash.orEmpty(), current.headersHash),
            state(previous?.headersOrderHash.orEmpty(), current.headersOrderHash),
            fieldOrderState(),
        ).any { it == "changed" }
        fields += "tailEffect=" + when (tailState) {
            "changed" -> "ephemeralTailOnly"
            "same" -> "none"
            else -> "unknown"
        }
        fields += "divergenceClass=" + when {
            systemState == "changed" -> "systemChanged"
            toolsState == "changed" -> "toolsChanged"
            mutation != null || history == "changed" || images == "changed" ->
                "localMutation"
            providerChanged -> "providerChanged"
            routingChanged -> "routingChanged"
            paramsChanged -> "paramsChanged"
            (history.startsWith("append") || history == "same") &&
                systemState == "same" && toolsState == "same" -> "appendOnly"
            else -> "legacyUnknown"
        }
        if (current.keySlot >= 0) fields += "keySlot=${current.keySlot}"
        // Full 64-hex component and aggregate hashes of this
        // request beside the same/changed states above, which are
        // truncated-hash proof only. Blank fulls (legacy caller
        // inputs) omit the field instead of inventing a value.
        listOf(
            "systemHashFull" to current.systemHashFull,
            "toolsHashFull" to current.toolsHashFull,
            "historyHashFull" to current.historyHashFull,
            "wireHistoryHashFull" to current.wireHistoryHashFull,
            "identityHashFull" to current.identityHashFull,
            "aggregateHashFull" to current.aggregateHashFull,
            "paramsHashFull" to current.paramsHashFull,
            "paramsNormalizedHashFull" to current.paramsNormalizedHashFull,
            "routingKeyHashFull" to current.keyHashFull,
            "stripHashFull" to current.stripHashFull,
            "safetyHashFull" to current.safetyHashFull,
            "fieldOrderHashFull" to current.fieldOrderHashFull,
            "metadataUserIdHashFull" to current.metadataUserIdHashFull,
            "headersHashFull" to current.headersHashFull,
            "headersOrderHashFull" to current.headersOrderHashFull,
            "wireHashFull" to current.wireHashFull,
            "endpointHashFull" to current.endpointHashFull,
            "modelHashFull" to current.modelHashFull,
            "keyIdentityHashFull" to current.keyIdentityHashFull,
            "tailHashFull" to current.tailHashFull,
        ).forEach { (name, value) ->
            if (value.matches(Regex("[0-9a-f]{64}"))) fields += "$name=$value"
        }
        mutation?.let { fields += it }
        extraDetail?.takeIf { it.isNotBlank() }?.let { fields += it }
        return CacheDiagnostics.sanitizeIdentityDetail(fields.joinToString(";"))
    }

    /**
     * Composite diff label between two snapshots, or "none" when the
     * prefix, parameters, key, and strip all match (or are unknown on
     * one side). Components join with '+' in wire order: system, tools,
     * messages, then params, key, and strip.
     */
    internal fun firstDiff(prev: Snapshot, current: Snapshot, messages: List<ChatMessage>): String =
        firstDiffComponents(prev, current, messages)
            .ifEmpty { listOf("none") }
            .joinToString("+")

    /**
     * Every changed element between two snapshots as allowlisted
     * components, capped at six. An empty list means no known change:
     * callers that need a label render it as "none", and wrappers keep
     * it beside their own component. Params, key, and strip compare
     * only when both sides carry a hash, so a legacy snapshot or a
     * caller that supplies no hashes can never invent those changes.
     */
    internal fun firstDiffComponents(
        prev: Snapshot,
        current: Snapshot,
        messages: List<ChatMessage>,
    ): List<String> {
        val components = mutableListOf<String>()
        components += systemDiff(prev, current)
        toolsDiff(prev, current)?.let { components += it }
        // Ephemeral tail messages never enter the snapshot, so indices
        // here are stable-history indices and the role lookup filters too.
        val stable = messages.filterNot { it.ephemeral }
        val overlap = minOf(prev.messageHashes.size, current.messageHashes.size)
        var mutated = false
        for (i in 0 until overlap) {
            if (prev.messageHashes[i] != current.messageHashes[i] &&
                prev.messageHashes[i] != current.legacyMessageHashes.getOrNull(i)) {
                val role = stable.getOrNull(i)?.role?.name
                components += if (role == null) "msg[$i]" else "msg[$i]($role)"
                mutated = true
                break
            }
        }
        when {
            // Pure growth is an append, with its size: no history-change
            // alarm, and the count says how much new tail is uncached.
            !mutated && current.messageHashes.size > prev.messageHashes.size ->
                components += "append(+${current.messageHashes.size - prev.messageHashes.size})"
            // Shrinkage, or a mutation that also resized the history,
            // keeps both numbers beside the mutation component.
            current.messageHashes.size != prev.messageHashes.size ->
                components += "msgCount(${prev.messageHashes.size}->${current.messageHashes.size})"
        }
        if (prev.paramsHash.isNotBlank() && current.paramsHash.isNotBlank() &&
            prev.paramsHash != current.paramsHash) components += "params"
        if (prev.keyHash.isNotBlank() && current.keyHash.isNotBlank() &&
            prev.keyHash != current.keyHash) components += "key"
        if (prev.stripHash.isNotBlank() && current.stripHash.isNotBlank() &&
            prev.stripHash != current.stripHash) components += "strip"
        return capComponents(components)
    }

    /**
     * Ordered section comparison by hash only: duplicate headings and
     * reordered sections are visible, where a heading-keyed map hid
     * both, and no heading text ever enters the label. The full raw
     * systemHash short-circuits the common unchanged case and catches
     * any change the section split might normalize away. A section
     * rewrite and a section-count change report both components.
     */
    private fun systemDiff(prev: Snapshot, current: Snapshot): List<String> {
        if (prev.systemHash.isNotBlank() && prev.systemHash == current.systemHash) {
            return emptyList()
        }
        // An empty section list is a legacy unknown, not a zero-section
        // system: only the raw hash may speak for it.
        if (prev.sections.isEmpty() || current.sections.isEmpty()) {
            return if (prev.systemHash.isNotBlank() && current.systemHash.isNotBlank()) {
                listOf("system")
            } else {
                emptyList()
            }
        }
        val components = mutableListOf<String>()
        val overlap = minOf(prev.sections.size, current.sections.size)
        for (i in 0 until overlap) {
            if (prev.sections[i].second != current.sections[i].second) {
                components += "system[$i]"
                break
            }
        }
        if (prev.sections.size != current.sections.size) {
            components += "systemCount(${prev.sections.size}->${current.sections.size})"
        }
        if (components.isEmpty() && prev.systemHash.isNotBlank() &&
            current.systemHash.isNotBlank()) {
            // Sections agree but the raw hash does not: trust the raw
            // hash when both sides have one. A missing hash on a legacy
            // snapshot with agreeing sections stays silent.
            components += "system"
        }
        return components
    }

    /**
     * Tool-list diff in wire order. Deferred tools append at the end:
     * the shared head is intact and only the list grew, which still
     * discards cached history after the tools, so it reports its own
     * component with both counts. A rewrite or reorder names the first
     * differing index; a pure shrink names the first missing index.
     * Legacy snapshots without per-tool hashes fall back to "tools".
     */
    private fun toolsDiff(prev: Snapshot, current: Snapshot): String? {
        if (toolsEquivalent(prev, current)) return null
        // An empty per-tool list with a non-empty tools hash is a legacy
        // unknown; an empty list whose hash is the empty-list hash is a
        // genuine zero-tool request and diffs by index and count below.
        val emptyToolsHash = hash("")
        if ((prev.toolHashes.isEmpty() && prev.toolsHash != emptyToolsHash) ||
            (current.toolHashes.isEmpty() && current.toolsHash != emptyToolsHash)) {
            return "tools"
        }
        val overlap = minOf(prev.toolHashes.size, current.toolHashes.size)
        for (i in 0 until overlap) {
            val equivalent = prev.toolHashes[i] == current.toolHashes[i] ||
                (i < current.legacyToolHashes.size &&
                    prev.toolHashes[i] == current.legacyToolHashes[i]) ||
                (i < prev.legacyToolHashes.size &&
                    prev.legacyToolHashes[i] == current.toolHashes[i])
            if (!equivalent) return "tools[$i]"
        }
        return when {
            current.toolHashes.size > prev.toolHashes.size ->
                "toolsAppend(${prev.toolHashes.size}->${current.toolHashes.size})"
            current.toolHashes.size < prev.toolHashes.size ->
                "tools[${current.toolHashes.size}]"
            else -> "tools"
        }
    }

    /** A component that means the cached prefix itself moved. */
    private fun isPrefixMutation(component: String): Boolean =
        component == "system" || component.startsWith("system[") ||
            component.startsWith("systemCount(") ||
            component == "tools" || component.startsWith("tools[") ||
            component.startsWith("toolsAppend") ||
            component.startsWith("msg[") || component.startsWith("msgCount(")

    /**
     * A component a change label may wrap. Append and none are stable
     * truth, and params/key/strip changes are routing truth; neither
     * proves the early-history rewrite the label claims.
     */
    private fun isLabelWorthy(component: String): Boolean = isPrefixMutation(component)

    /**
     * Wrapper plus change label plus underlying diff, capped at six
     * components. Secondary counts and params drop first; the wrapper,
     * the change label, and the earliest prefix mutation always stay.
     */
    private fun composeLabel(
        wrapper: String?,
        changeLabel: String?,
        underlying: List<String>,
    ): String = capComponents(listOfNotNull(wrapper, changeLabel) + underlying)
        .joinToString("+")

    private fun capComponents(components: List<String>): List<String> {
        val distinct = components.distinct()
        val max = CacheDiagnostics.MAX_FIRST_DIFF_COMPONENTS
        if (distinct.size <= max) return distinct
        fun rank(component: String): Int = when {
            component in CacheDiagnostics.FIRST_REQUEST_LABELS ||
                CacheDiagnostics.isChangeLabel(component) -> 0
            component == "system" || component.startsWith("system[") -> 1
            component == "tools" || component.startsWith("tools[") ||
                component.startsWith("toolsAppend") -> 2
            component.startsWith("msg[") -> 3
            component == "key" -> 4
            component == "strip" -> 5
            component == "params" -> 6
            component.startsWith("systemCount(") -> 7
            component.startsWith("msgCount(") -> 8
            component.startsWith("append") -> 9
            else -> 10
        }
        val kept = distinct.withIndex()
            .sortedWith(compareBy({ rank(it.value) }, { it.index }))
            .take(max)
            .map { it.index }
            .toSet()
        return distinct.filterIndexed { index, _ -> index in kept }
    }

    /**
     * Identity is "type|baseUrl|model" from callers. Canonicalize the
     * endpoint segment so equivalent spellings (case, default port,
     * trailing slash) do not read as a provider switch.
     */
    internal fun canonicalIdentity(identity: String): String {
        val parts = identity.split("|", limit = 3)
        if (parts.size != 3) return identity
        return parts[0] + "|" +
            com.androidharness.app.llm.canonicalEndpoint(parts[1]) + "|" + parts[2]
    }

    private fun hash(text: String): String = hashFull(text).take(16)

    /** Full 64-hex SHA-256; every truncated hash here is its prefix. */
    private fun hashFull(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.updateUtf8(text)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun splitSections(system: String): List<Pair<String, String>> {
        val matches = Regex("^# .+", RegexOption.MULTILINE).findAll(system).toList()
        if (matches.isEmpty()) return listOf("(preamble)" to system)
        val result = mutableListOf<Pair<String, String>>()
        if (matches.first().range.first > 0) {
            result += "(preamble)" to system.substring(0, matches.first().range.first)
        }
        matches.forEachIndexed { i, match ->
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else system.length
            result += match.value.trim() to system.substring(match.range.first, end)
        }
        return result
    }
}
