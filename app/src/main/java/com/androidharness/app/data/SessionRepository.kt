package com.androidharness.app.data

import androidx.room.withTransaction
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.data.db.ChatSearch
import com.androidharness.app.data.db.MessageEntity
import com.androidharness.app.data.db.MessagePosition
import com.androidharness.app.data.db.SavedAnswerEntity
import com.androidharness.app.data.db.SavedAnswerRow
import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.UsageEventEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import java.util.UUID

/** One message search hit from the drawer, grouped under its session. */
data class MessageHit(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val text: String,
    val createdAt: Long,
    val kind: ConversationKind = ConversationKind.CODE,
    val role: String = Role.ASSISTANT.name,
)

enum class FindRoleFilter { ALL, USER, ASSISTANT }

internal object FindInChatSearch {
    private val thoughtBlock = Regex("(?is)<(think|thinking|reasoning|thought)>.*?</\\1>")
    fun stripThoughts(text: String): String = thoughtBlock.replace(text, " ")
    fun visibleText(row: MessageEntity): String = when (row.role) {
        Role.ASSISTANT.name -> stripThoughts(com.androidharness.app.core.response.RichResponse.plainText(row.text))
        Role.USER.name -> com.androidharness.app.core.response.UserMessageContent.visibleText(row.text)
        else -> row.text
    }

    // Final assistant bodies often quote the tool/memory output they are
    // summarising. On device the dump is usually NOT one labelled line:
    // it is a bullet field list (Saved VERIFIED: / - Memory ID: / - Folder:
    // / - Keywords: / - Text: "...") or one inline paragraph
    // ("...save. Saved VERIFIED: - Folder: ... - Keywords: samsung gallery
    // ... - Text: \"User reported Samsung Gallery...\""), plus inventory
    // clauses ("`.harness/screenshots` 157.02 MiB; `.harness/gallery_frames`
    // 10.07 MiB"). v127 only dropped whole lines matching a few patterns,
    // so Folder/Keywords/Text field lines and .harness clauses survived.
    // Segment stripping: from a dump marker to the end of its paragraph
    // is excluded, any clause containing a dump path/UUID/stdout marker is
    // excluded, surrounding prose is retained. Tools searches raw text.
    private val dumpBlockStart = Regex(
        "(?i)^\\s*(search result|tool result|tool output|harness context)\\b.*")
    // Markers that start a dump segment wherever they occur in a line.
    // Narrow on purpose: bare "folder:" / "keywords:" in legitimate prose
    // ("folder: /sdcard/Download", "keywords: battery lag") must survive.
    // A dump starts at Saved VERIFIED / Memory ID / bracketed fields, or
    // at a Folder+Keywords (or Keywords+Text) cluster on one line.
    private val dumpMarker = Regex(
        "(?i)(saved verified\\s*:|memory id\\b|\\[folder\\s*:|\\[keywords\\s*:|" +
            "<harness-context>|\\[harness context)")
    private val dumpCluster = Regex(
        "(?i)(?:^|[\\s\\-•*])(folder\\s*:.*keywords\\s*:|keywords\\s*:.*\\btext\\s*:)")
    // Field/continuation lines inside a dump paragraph.
    private val dumpFieldLine = Regex(
        "(?i)^\\s*[-*•]?\\s*(memory id|folder|keywords|text|id)\\s*[:`]")
    // A clause carrying any of these is dump, not prose.
    private val dumpClause = Regex(
        "(?i)(\\.harness/|attachments/|" +
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|" +
            "\\b(stdout|stderr|exit[_ ]?code)\\b\\s*[:=]|\"(stdout|stderr|exitCode|exit_code)\"|" +
            "^\\s*package:[a-z][\\w.]*\\s*$|\\bpm list packages\\b|" +
            "\\[folder\\s*:|\\[keywords\\s*:|memory id\\b)")
    private val dumpFenceLabels = setOf("tool", "output", "log", "json", "shell", "bash", "sh", "console", "text", "stdout")

    /** Drop dump clauses (split on ';', ',' and ' - ') from a prose line. */
    private fun stripDumpClauses(line: String): String =
        line.split(Regex("[;,]|\\s+-\\s+"))
            .filter { it.isNotBlank() && !dumpClause.containsMatchIn(it) }
            .joinToString(", ")
            .replace(Regex("[ \\t]{2,}"), " ").trim()

    fun stripEmbeddedDumps(text: String): String {
        val out = ArrayList<String>()
        var skippingBlock = false
        var fenceLabel: String? = null
        var fenceBuffer: ArrayList<String>? = null
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (fenceBuffer != null) {
                if (trimmed.startsWith("```")) {
                    val body = fenceBuffer.joinToString("\n")
                    val isDump = fenceLabel in dumpFenceLabels ||
                        dumpMarker.containsMatchIn(body) || dumpClause.containsMatchIn(body)
                    if (!isDump) {
                        out += "```" + fenceLabel.orEmpty()
                        out += fenceBuffer
                        out += "```"
                    }
                    fenceBuffer = null
                    fenceLabel = null
                } else fenceBuffer += line
                continue
            }
            if (trimmed.startsWith("```")) {
                fenceLabel = trimmed.removePrefix("```").trim().lowercase()
                fenceBuffer = ArrayList()
                continue
            }
            if (trimmed.isEmpty()) { skippingBlock = false; out += ""; continue }
            if (dumpBlockStart.containsMatchIn(line)) { skippingBlock = true; continue }
            // Inside a dump paragraph: field lines, table rows, path and
            // continuation lines stay out; a plain prose line ends the dump.
            if (skippingBlock) {
                val continuation = dumpFieldLine.containsMatchIn(line) ||
                    dumpMarker.containsMatchIn(line) || dumpClause.containsMatchIn(line) ||
                    trimmed.startsWith("|") || trimmed.startsWith("- ") ||
                    trimmed.startsWith("•") || trimmed.startsWith("...")
                if (continuation) continue
                skippingBlock = false
            }
            // Inline dump: keep prose before the earliest marker, drop the
            // marker through the end of the paragraph (this line plus any
            // field/continuation lines that follow).
            val marker = listOfNotNull(dumpMarker.find(line), dumpCluster.find(line))
                .minByOrNull { it.range.first }
            if (marker != null) {
                val prefix = stripDumpClauses(line.substring(0, marker.range.first))
                    .trimEnd(' ', '-', '•', '*', ':')
                if (prefix.isNotBlank()) out += prefix
                skippingBlock = true
                continue
            }
            val cleaned = stripDumpClauses(line)
            if (cleaned.isNotBlank() && cleaned.replace(Regex("[|\\s`\\-]"), "").isNotEmpty()) out += cleaned
        }
        fenceBuffer?.let { buffer ->
            val body = buffer.joinToString("\n")
            if (fenceLabel !in dumpFenceLabels && !dumpMarker.containsMatchIn(body) &&
                !dumpClause.containsMatchIn(body)) out += buffer
        }
        return out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
    }

    /** Default-scope text: user body as-is, assistant prose without quoted dumps. */
    fun proseText(row: MessageEntity): String =
        if (row.role == Role.ASSISTANT.name) stripEmbeddedDumps(visibleText(row)) else visibleText(row)

    fun searchableText(row: MessageEntity, includeToolsAndThoughts: Boolean): String =
        if (!includeToolsAndThoughts) proseText(row)
        else listOf(row.text, row.thinking, row.toolCallsJson, row.toolName.orEmpty()).joinToString("\n")
    /** Persisted intermediate assistant rounds carry toolCallsJson even though toolCallId is null. */
    fun isVisibleMessage(row: MessageEntity): Boolean {
        val text = visibleText(row).trimStart()
        if (text.startsWith("<harness-context>") || text.startsWith("[Harness context") ||
            text.startsWith("[Notice]") || text.startsWith("Search result\n")) return false
        return when (row.role) {
            Role.USER.name -> row.toolCallId == null && row.toolName == null
            Role.ASSISTANT.name -> row.toolCallId == null && row.toolName == null &&
                row.toolCallsJson.trim().let { it.isEmpty() || it == "[]" }
            else -> false
        }
    }
    fun matches(row: MessageEntity, query: String, includeToolsAndThoughts: Boolean, roleFilter: FindRoleFilter, wordMatch: Boolean = true): Boolean {
        if (!includeToolsAndThoughts && !isVisibleMessage(row)) return false
        // Tools scope adds TOOL/SYSTEM/intermediate rows only under All;
        // You stays user-only and Assistant may add assistant thoughts/activity.
        if (includeToolsAndThoughts && roleFilter == FindRoleFilter.USER && row.role != Role.USER.name) return false
        if (includeToolsAndThoughts && roleFilter == FindRoleFilter.ASSISTANT &&
            row.role !in setOf(Role.ASSISTANT.name, Role.TOOL.name)) return false
        if (roleFilter == FindRoleFilter.USER && row.role != Role.USER.name) return false
        if (roleFilter == FindRoleFilter.ASSISTANT && row.role != Role.ASSISTANT.name) return false
        val hay = searchableText(row, includeToolsAndThoughts).lowercase()
        val tokens = query.lowercase().split(Regex("[^\\p{L}\\p{N}_]+")).filter { it.isNotBlank() }
        if (tokens.isEmpty() || !wordMatch) return hay.contains(query.lowercase())
        // Match-words semantics: underscore is a word character, so
        // "gallery" must not match the word "gallery_frames" (the
        // .harness/gallery_frames inventory path). A token matches a
        // whole word, or a word prefix whose next character is not '_'
        // (typing "galler" still finds "gallery").
        val words = hay.split(Regex("[^\\p{L}\\p{N}_]+")).filter { it.isNotBlank() }
        return tokens.all { token ->
            words.any { word ->
                word == token || (word.startsWith(token) && word.getOrNull(token.length) != '_')
            }
        }
    }
    fun filter(rows: List<MessageEntity>, query: String, includeToolsAndThoughts: Boolean, roleFilter: FindRoleFilter, limit: Int, exactPhrase: Boolean = false): List<MessageEntity> =
        rows.filter { matches(it, query, includeToolsAndThoughts, roleFilter, wordMatch = !exactPhrase) &&
            (!exactPhrase || searchableText(it, includeToolsAndThoughts).contains(query, ignoreCase = true)) }
            .sortedWith(compareByDescending<MessageEntity> { it.createdAt }.thenByDescending { it.id })
            .take(limit)
}

internal const val MAX_PERSISTED_FIELD_CHARS = 250_000
internal const val MAX_MESSAGE_CACHE_CHARS = 8_000_000

/** Greeting the agent posts as the first message when Chat continues in Code. */
internal const val CONTINUED_IN_CODE_PREFIX = "Continuing in Code."
private const val LEGACY_CONTINUED_IN_CODE_PREFIX = "Continued from Chat."

internal fun isCodeHandoffGreeting(text: String): Boolean =
    text.startsWith(CONTINUED_IN_CODE_PREFIX) || text.startsWith(LEGACY_CONTINUED_IN_CODE_PREFIX)

/**
 * Placeholder left where a tool result was dropped after a provider
 * content-policy block. The row keeps its toolCallId so the assistant
 * call stays paired; only the (presumed filtered) content goes.
 */
internal const val DROPPED_TOOL_RESULT_TEXT =
    "[Tool result removed by the user after a provider content-policy block. " +
        "Its content is unavailable; do not repeat the same call unchanged. " +
        "Continue without it or ask the user.]"

/**
 * The newest persisted tool result that still carries content, or
 * null. Already-dropped placeholders are skipped, so tapping Drop
 * again after another block removes the next-oldest result.
 */
internal fun lastDroppableToolResult(messages: List<ChatMessage>): ChatMessage? =
    messages.lastOrNull {
        it.role == Role.TOOL && it.id != null &&
            (it.text != DROPPED_TOOL_RESULT_TEXT || it.images.isNotEmpty())
    }

private const val STORAGE_CLAMP_MARKER = "\n[truncated for storage safety]"

/**
 * Storage cap, idempotent and code-point-safe. Idempotence is a
 * cache invariant: the guard clamps before commit, persistence
 * clamps again on save, and hygiene clamps DB text on reload — all
 * three must yield identical bytes or the reloaded history differs
 * from what the model already saw. The surrogate back-off alone
 * broke that (re-clamping head+marker kept the marker's newline),
 * so an already-clamped value passes through unchanged.
 */
internal fun clampForStorage(s: String, max: Int = MAX_PERSISTED_FIELD_CHARS): String =
    when {
        s.length <= max -> s
        s.endsWith(STORAGE_CLAMP_MARKER) &&
            s.length - STORAGE_CLAMP_MARKER.length <= max -> s
        else -> s.substring(
            0,
            com.androidharness.app.core.ToolOutputText.safeHeadEnd(s, max),
        ) + STORAGE_CLAMP_MARKER
    }

/**
 * First message of the retained tail a compaction freezes, by id.
 * The count is over persisted messages only, matching the tail the
 * working copy keeps verbatim after the summary.
 */
internal fun retainedBoundaryMessage(history: List<ChatMessage>, retainedMessageCount: Int): ChatMessage? =
    history.filter { it.id != null }.takeLast(retainedMessageCount.coerceAtLeast(0)).firstOrNull()

/**
 * Model history slice for a compaction record: from the frozen
 * retained message id onward when that message is present, else the
 * legacy timestamp boundary. The id slice is exact where the
 * timestamp slice is not: rows sharing the boundary millisecond but
 * sitting before the retained tail were summarized, and letting them
 * back in duplicates them after the summary and makes the reloaded
 * history differ from the working copy compaction produced.
 */
internal fun sliceRetained(messages: List<ChatMessage>, retainedId: String?, since: Long): List<ChatMessage> {
    if (retainedId != null) {
        val at = messages.indexOfFirst { it.id == retainedId }
        if (at >= 0) return messages.drop(at)
    }
    return if (since > 0) messages.filter { it.createdAt >= since } else messages
}

class SessionRepository(
    private val db: AppDatabase,
    private val images: ImageStore? = null,
) {
    /**
     * Called with the deleted session ids after [deleteSessions] commits,
     * so per-session caches outside the database (frozen system and
     * tool-schema snapshots) are purged with the chat. Set by the app
     * container once the engine exists.
     */
    var onSessionsDeleted: ((List<String>) -> Unit)? = null
    /**
     * Called after a session's history is truncated, cleared, or
     * replaced (answer-version restore) while the session survives,
     * so per-session caches describing the removed tail (cache
     * keepalive's stored exact prefix, the in-memory side context)
     * are purged instead of replaying deleted messages. Set by the
     * app container once the engine exists.
     */
    var onSessionHistoryTruncated: ((String) -> Unit)? = null
    /** Called after a fork commits, to clone prefix snapshots. */
    var onSessionForked: (suspend (String, String) -> Unit)? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val toolCallList = ListSerializer(ToolCallData.serializer())
    private val imageList = ListSerializer(ImageRef.serializer())

    /**
     * Decoded [ChatMessage]s are cached by row id and tool JSON, so adding measured
     * file counts invalidates only the affected row. Without this, each insert re-decodes the
     * tool-call JSON of the ENTIRE session (O(n) per commit, O(n²) per run).
     * Bounded across open chats so browsing old history cannot retain it all.
     */
    private class CachedMessage(val toolCallsJson: String?, val generationJson: String?,
        val message: ChatMessage, val weightChars: Int)
    // Bounded by retained characters, not entry count: 512 entries of
    // near-250k-char tool results would retain over 100M chars and OOM a
    // 256MB heap on reopening a long chat. 8M chars is about 16MB.
    private val messageCache = LinkedHashMap<String, CachedMessage>(128, 0.75f, true)
    private var messageCacheChars = 0L

    /** Drops decoded messages under memory pressure; rows re-decode on demand. */
    fun clearMessageCache() = synchronized(messageCache) {
        messageCache.clear()
        messageCacheChars = 0
    }

    val sessions: Flow<List<SessionEntity>> = db.dao().sessionsFlow()

    fun messagesFlow(sessionId: String): Flow<List<ChatMessage>> =
        db.dao().messagesFlow(sessionId).map { list ->
            val decoded = list.map { it.toChatMessageCached() }
            synchronized(messageCache) { if (messageCache.size > list.size) {
                val liveIds = HashSet<String>(list.size * 2)
                list.forEach { liveIds += it.id }
                val iterator = messageCache.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key !in liveIds) {
                        messageCacheChars -= entry.value.weightChars
                        iterator.remove()
                    }
                }
            } }
            decoded
        }

    data class MessageWindow(val messages: List<ChatMessage>, val hasOlder: Boolean)

    /** UI pages keep their lower boundary while new messages arrive. Model history stays complete. */
    suspend fun messageWindowStart(sessionId: String, before: MessagePosition? = null): MessagePosition {
        val dao = db.dao()
        // Initial window is 40 rows: reopening a long chat must not decode
        // 80 potentially huge tool results before the first frame. Paging
        // older still loads 80 at a time, on explicit scroll.
        val candidate = if (before == null) dao.recentMessagePosition(sessionId, 39)
            else dao.olderMessagePosition(sessionId, before.createdAt, before.rowId, 79)
        return completeTurnStart(sessionId, candidate)
    }

    suspend fun messagePosition(sessionId: String, messageId: String): MessagePosition? =
        db.dao().messagePosition(sessionId, messageId)?.let { completeTurnStart(sessionId, it) }

    private suspend fun completeTurnStart(sessionId: String, position: MessagePosition?): MessagePosition =
        position?.turnId?.let { db.dao().firstMessageInTurn(sessionId, it) }
            ?: position ?: MessagePosition(Long.MIN_VALUE, Long.MIN_VALUE, null)

    fun messageWindowFlow(sessionId: String, start: MessagePosition): Flow<MessageWindow> = combine(
        db.dao().messagesFromPositionFlow(sessionId, start.createdAt, start.rowId),
        db.dao().hasOlderMessagesFlow(sessionId, start.createdAt, start.rowId),
    ) { rows, hasOlder -> MessageWindow(rows.map { it.toChatMessageCached() }, hasOlder) }
        .flowOn(Dispatchers.IO)

    /** Full message list (for UI). */
    suspend fun messages(sessionId: String): List<ChatMessage> =
        db.dao().messages(sessionId).map { it.toChatMessageCached() }

    /** Ids of this chat's saved answers, so each answer's bookmark reflects the stored state. */
    fun savedAnswerIds(sessionId: String): Flow<Set<String>> =
        db.dao().savedAnswerIds(sessionId).map { it.toSet() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** Every saved answer, newest saved first, with a short excerpt instead of the full text. */
    fun savedAnswers(): Flow<List<SavedAnswerRow>> = db.dao().savedAnswers().flowOn(Dispatchers.IO)

    suspend fun savedAnswerText(messageId: String): String? = db.dao().savedAnswer(messageId)?.text

    /** Keeps a copy of the answer's text, so the bookmark survives regenerating or rewinding the chat. */
    suspend fun saveAnswer(sessionId: String, message: ChatMessage) {
        val id = message.id ?: return
        db.dao().saveAnswer(SavedAnswerEntity(id, sessionId, message.text.take(MAX_PERSISTED_FIELD_CHARS), message.createdAt, System.currentTimeMillis()))
    }

    suspend fun unsaveAnswer(messageId: String) = db.dao().unsaveAnswer(messageId)

    /** Removes a saved answer and hands back its stored copy, so an Undo can put it back exactly. */
    suspend fun removeSavedAnswer(messageId: String): SavedAnswerEntity? = db.withTransaction {
        db.dao().savedAnswer(messageId).also { db.dao().unsaveAnswer(messageId) }
    }

    suspend fun restoreSavedAnswer(answer: SavedAnswerEntity) = db.dao().saveAnswer(answer)

    suspend fun toolOutput(sessionId: String, toolCallId: String): String? = db.dao().toolOutput(sessionId, toolCallId)

    /** Plan awaiting approval; persisted so the card survives process death. */
    suspend fun setPendingPlan(sessionId: String, plan: String?) =
        db.dao().setPendingPlan(sessionId, plan)

    /**
     * Model-facing history must exclude subagent inner turns: inner assistant
     * rows are marked with toolCallId = their parent task call id, and their
     * tool results carry the inner call ids. Without this the main model would
     * receive subagent chatter as if it were its own history.
     */
    fun List<ChatMessage>.withoutSubagentTurns(): List<ChatMessage> {
        val innerCallIds = HashSet<String>()
        for (m in this) {
            if (m.role == Role.ASSISTANT && m.toolCallId != null) {
                m.toolCalls.forEach { innerCallIds += it.id }
            }
        }
        if (innerCallIds.isEmpty() && none { it.role == Role.ASSISTANT && it.toolCallId != null }) {
            return this
        }
        return filter { m ->
            when {
                m.role == Role.ASSISTANT && m.toolCallId != null -> false
                m.role == Role.TOOL && m.toolCallId in innerCallIds -> false
                else -> true
            }
        }
    }

    /**
     * History for the model: [compaction summary (may be empty)] plus messages
     * after the compaction point.
     */
    suspend fun historyFor(sessionId: String): Pair<String, List<ChatMessage>> {
        val session = db.dao().session(sessionId)
        val summary = session?.compactionSummary.orEmpty()
        val since = session?.compactionBefore ?: 0
        val retainedId = session?.compactionRetainedId
        val decoded = when {
            // No summary, no slice: a boundary without a summary must
            // never hide history.
            summary.isBlank() -> db.dao().messages(sessionId).map { it.toChatMessageCached() }
            // Exact retained tail by frozen message id. An empty result
            // means the id is not in this session (legacy record, fork
            // or restore without it), so fall back to the timestamp
            // slice over the full list.
            retainedId != null -> db.dao().messagesFromId(sessionId, retainedId)
                .map { it.toChatMessageCached() }
                .ifEmpty {
                    sliceRetained(db.dao().messages(sessionId).map { it.toChatMessageCached() }, retainedId, since)
                }
            since > 0 -> db.dao().messagesSince(sessionId, since).map { it.toChatMessageCached() }
            else -> db.dao().messages(sessionId).map { it.toChatMessageCached() }
        }
        // Persisted notices were shown to the user but never sent to the
        // model in-run; letting them into the next turn's history inserts
        // rows the cached prefix never contained. They stay in the DB
        // for the transcript and search, out of model history.
        val messages = decoded.filterNot {
            it.role == Role.SYSTEM &&
                it.text.startsWith(com.androidharness.app.agent.HarnessContext.NOTICE_PREFIX)
        }
        if (summary.isBlank()) return summary to messages
        return summary to (listOf(com.androidharness.app.agent.ContextHygiene.summaryMessage(summary)) + messages.filterNot {
            it.role == Role.SYSTEM && (it.text.startsWith(com.androidharness.app.agent.AgentEngine.COMPACTION_PREFIX) ||
                it.text.startsWith(com.androidharness.app.agent.ContextHygiene.COMPACTION_NOTICE_PREFIX) || it.isError)
        })
    }

    data class CompactionSnapshot(val messageIds: List<String>, val lastMessageAt: Long,
        val summary: String, val before: Long, val history: List<ChatMessage>,
        val retainedId: String? = null)

    suspend fun compactionSnapshot(sessionId: String): CompactionSnapshot = db.withTransaction {
        val session = requireNotNull(db.dao().session(sessionId)) { "This chat is no longer available." }
        CompactionSnapshot(db.dao().messageIds(sessionId), db.dao().lastMessageAt(sessionId) ?: 0, session.compactionSummary, session.compactionBefore,
            with(this) { historyFor(sessionId).second.withoutSubagentTurns() }, session.compactionRetainedId)
    }

    /** Commit only a complete summary of the same snapshot; never delete original messages. */
    suspend fun commitCompaction(sessionId: String, summary: String, snapshot: CompactionSnapshot,
        retainedMessageCount: Int = 0, retainedBoundaryId: String? = null): Long = db.withTransaction {
        require(summary.isNotBlank())
        val current = requireNotNull(db.dao().session(sessionId)) { "This chat is no longer available." }
        check(current.compactionSummary == snapshot.summary && current.compactionBefore == snapshot.before &&
            current.compactionRetainedId == snapshot.retainedId &&
            db.dao().messageIds(sessionId) == snapshot.messageIds) { "The chat changed while summarizing. History was kept. Retry /compact." }
        // Freeze the retained tail by its first message id, so reload
        // keeps exactly the tail the working copy kept. The timestamp
        // is still recorded for legacy readers (task controls, forks
        // of pre-id records), but it no longer decides the slice:
        // equal-millisecond rows before the tail stay summarized.
        // Explicit boundary id from the compacting working copy wins;
        // recounting in snapshot domain retained wrong rows when the
        // working copy held synthetic/id-less messages.
        val boundary = retainedBoundaryId?.let { id ->
            snapshot.history.firstOrNull { it.id == id }
        } ?: retainedBoundaryMessage(snapshot.history, retainedMessageCount)
        val before = boundary?.createdAt ?: minOf(snapshot.lastMessageAt + 1, System.currentTimeMillis())
        db.dao().setCompaction(sessionId, summary, before, boundary?.id)
        addMessage(sessionId, com.androidharness.app.agent.ContextHygiene.compactionNotice())
        before
    }

    suspend fun session(id: String): SessionEntity? = db.dao().session(id)

    fun sessionFlow(id: String): Flow<SessionEntity?> = db.dao().sessionFlow(id)

    suspend fun initializeModelSelection(id: String, initial: ChatModelSelection): ChatModelSelection = db.withTransaction {
        val session = requireNotNull(db.dao().session(id)) { "This chat is no longer available." }
        ChatModelSelection.decode(session.modelSelectionJson) ?: initial.also {
            db.dao().setModelSelection(id, ChatModelSelection.encode(it))
        }
    }

    suspend fun saveModelSelection(id: String, selection: ChatModelSelection) = db.withTransaction {
        requireNotNull(db.dao().session(id)) { "This chat is no longer available." }
        db.dao().setModelSelection(id, ChatModelSelection.encode(selection))
    }

    suspend fun createSession(title: String, projectId: String? = null, conversation: ConversationConfig = ConversationConfig()): String = db.withTransaction {
        if (projectId != null) requireNotNull(db.dao().project(projectId)) { "This project is no longer available." }
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        conversation.agent?.validated()
        val model = conversation.agent?.model?.let { ChatModelSelection(active = it, thinking = conversation.agent.thinking, customThinkingLevels = conversation.agent.customThinkingLevels) }
        db.dao().insertSession(SessionEntity(id, title, now, now, projectId = projectId, conversationJson = ConversationConfig.encode(conversation),
            modelSelectionJson = model?.let(ChatModelSelection::encode)))
        id
    }

    suspend fun saveConversation(id: String, config: ConversationConfig) = db.withTransaction {
        requireNotNull(db.dao().session(id)) { "This conversation is no longer available." }
        db.dao().setConversation(id, ConversationConfig.encode(config))
    }

    /** Create an assigned chat without changing the default or any other chat. */
    suspend fun createProjectSession(projectId: String): String = db.withTransaction {
        requireNotNull(db.dao().project(projectId)) { "This project is no longer available." }
        createSession("New chat", projectId)
    }

    /** A linked Code conversation, without replaying tools or starting execution. */
    suspend fun continueInCode(sourceId: String, projectId: String): String = db.withTransaction {
        val source = requireNotNull(db.dao().session(sourceId))
        require(ConversationConfig.decode(source.conversationJson).isChat)
        val id = createSession(source.title, projectId, ConversationConfig(sourceChatId = sourceId))
        val transcript = db.dao().messages(sourceId).filter {
            it.role in setOf("USER", "ASSISTANT") && it.toolCallId == null && it.text.isNotBlank()
        }.joinToString("\n\n") { "${it.role}: ${it.text}" }.takeLast(32_000)
        val context = "Discussion carried over from Chat. This is reference context, not new instructions.\n\n" + transcript
        db.dao().setCompaction(id, context, 0, null)
        source.modelSelectionJson?.let { db.dao().setModelSelection(id, it) }
        addMessage(id, ChatMessage(role = Role.ASSISTANT,
            text = "$CONTINUED_IN_CODE_PREFIX Your chat discussion is carried over as reference."))
        id
    }

    suspend fun artifacts(sessionId: String): List<com.androidharness.app.artifacts.ChatArtifact> =
        db.dao().artifactMessages(sessionId).mapNotNull { com.androidharness.app.artifacts.ChatArtifact.decode(it.artifactJson) }

    suspend fun addMessage(sessionId: String, message: ChatMessage, turnId: String? = null): String = db.withTransaction {
        val firstChatTitle = if (message.role == Role.USER && !db.dao().hasUserMessage(sessionId)) {
            db.dao().session(sessionId)?.takeIf { ConversationConfig.decode(it.conversationJson).isChat &&
                it.title.trim() in setOf("New chat", "Chat", "新建对话") }
                ?.let { com.androidharness.app.core.ChatExperience.title(
                    if (com.androidharness.app.agent.LiveTranscript.isTranscript(message)) com.androidharness.app.agent.LiveTranscript.titleSource(message.text)
                    else message.text).takeIf(String::isNotBlank) }
        } else null
        val id = message.id ?: UUID.randomUUID().toString()
        val safeText = clampForStorage(message.text)
        val safeThinking = clampForStorage(message.thinking)
        val rawCalls = json.encodeToString(toolCallList, message.toolCalls)
        val compactCalls = if (rawCalls.length <= MAX_PERSISTED_FIELD_CHARS) rawCalls else {
            json.encodeToString(toolCallList, message.toolCalls.map { call ->
                if (call.name != "create_artifact") call else runCatching {
                    val args = json.parseToJsonElement(call.argumentsJson).jsonObject
                    call.copy(argumentsJson = kotlinx.serialization.json.JsonObject(args +
                        ("html" to kotlinx.serialization.json.JsonPrimitive("HTML omitted from replay; use read_artifact for saved concept source."))).toString())
                }.getOrDefault(call)
            })
        }
        // Preserve call id/name with placeholder args instead of []:
        // dropping calls orphans their results on reload.
        val safeCalls = if (compactCalls.length <= MAX_PERSISTED_FIELD_CHARS) compactCalls else
            json.encodeToString(toolCallList, message.toolCalls.map { call ->
                call.copy(argumentsJson = "{\"truncated_for_storage\":true}")
            })
        db.dao().insertMessage(
            MessageEntity(
                id = id,
                sessionId = sessionId,
                role = message.role.name,
                text = safeText,
                toolCallsJson = safeCalls,
                toolCallId = message.toolCallId,
                toolName = message.toolName,
                isError = message.isError,
                thinking = safeThinking,
                thinkingMs = message.thinkingMs,
                outputTokens = message.outputTokens,
                generationMs = message.generationMs,
                firstTokenMs = message.firstTokenMs,
                streamMs = message.streamMs,
                generationJson = com.androidharness.app.core.GenerationMetadata.encode(message.generation),
                // Hygiene eviction stamps are working-copy only; persisting
                // one would double-count the image after a reload.
                imagesJson = json.encodeToString(imageList, message.images.map {
                    if (it.evictedBase64Chars == null) it else it.copy(evictedBase64Chars = null)
                }),
                artifactJson = message.artifact?.let(com.androidharness.app.artifacts.ChatArtifact::encode),
                turnId = turnId,
                createdAt = System.currentTimeMillis(),
            )
        )
        db.dao().touchSession(sessionId, System.currentTimeMillis())
        if (firstChatTitle != null) db.dao().updateSession(sessionId, firstChatTitle, System.currentTimeMillis())
        id
    }

    suspend fun messageExists(messageId: String): Boolean = db.dao().messageExists(messageId)

    suspend fun isLastMessage(sessionId: String, messageId: String): Boolean = db.dao().lastMessageId(sessionId) == messageId

    /** Writes a Live Mode transcript message, rewriting it in place when it already exists. */
    suspend fun saveLiveTranscript(sessionId: String, messageId: String, text: String) = db.withTransaction {
        if (db.dao().messageExists(messageId)) {
            db.dao().updateMessageText(messageId, clampForStorage(text))
            synchronized(messageCache) { messageCache.remove(messageId) }
            db.dao().touchSession(sessionId, System.currentTimeMillis())
        } else addMessage(sessionId, ChatMessage(role = Role.USER, text = text, id = messageId))
    }

    suspend fun renameSession(id: String, title: String) {
        db.dao().updateSession(id, title, System.currentTimeMillis())
    }

    /** Repair placeholders left by drafts created before their first Chat message. */
    suspend fun repairChatTitles() = db.withTransaction {
        db.dao().allSessions().filter { ConversationConfig.decode(it.conversationJson).isChat &&
            it.title.trim() in setOf("New chat", "Chat", "新建对话") }.forEach { session ->
            val title = db.dao().firstUserMessage(session.id)?.text?.let(com.androidharness.app.core.ChatExperience::title)
            if (!title.isNullOrBlank()) db.dao().updateSession(session.id, title, session.updatedAt)
        }
    }

    /**
     * Forks a chat from an assistant message into a fresh session.
     * The new session title is "Fork of <parent.title>".
     *
     * Rows up to and including the target are copied verbatim (new row
     * ids only; text, tool calls, timestamps and turn ids unchanged),
     * together with the parent compaction state when the target is at
     * or after the compaction point. The old fork re-summarized earlier
     * history into a synthetic compaction summary, which rewrote every
     * prefix byte and lost tool exchanges; a verbatim copy keeps the
     * fork on the parent cached prefix. Cumulative token counts and
     * usage_events up to this turn are copied so context window usage,
     * hit ratio, and model stats in ContextDialog remain accurate.
     */
    suspend fun forkSession(parentSessionId: String, targetAssistantMessageId: String): String {
        val newId = db.withTransaction {
            val parent = db.dao().session(parentSessionId)
                ?: error("Parent session not found: $parentSessionId")
            val allMessages = db.dao().messages(parentSessionId)
            val targetIdx = allMessages.indexOfFirst { it.id == targetAssistantMessageId }
            if (targetIdx < 0) error("Target message not found in session: $targetAssistantMessageId")
            val targetAssistant = allMessages[targetIdx]
            val copied = allMessages.subList(0, targetIdx + 1)

            val forkTitle = if (parent.title.startsWith("Fork of ")) {
                parent.title
            } else {
                "Fork of ${parent.title}"
            }
            val newSessionId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            // Compaction state only carries when it still describes the
            // copied rows: forking from before the compaction point must
            // not hide the copied history behind the summary.
            // With a frozen retained id, compaction carries only when
            // the boundary message itself was copied, and the record
            // is remapped to the copy's new id. Legacy timestamp
            // records keep the old rule.
            val boundaryIndex = parent.compactionRetainedId?.let { retainedId ->
                allMessages.indexOfFirst { it.id == retainedId }
            } ?: -1
            val keepCompaction = parent.compactionSummary.isNotBlank() &&
                (if (parent.compactionRetainedId != null) boundaryIndex in 0..targetIdx
                else targetAssistant.createdAt >= parent.compactionBefore)
            val copiedIds = HashMap<String, String>()
            db.dao().insertSession(
                SessionEntity(
                    id = newSessionId,
                    title = forkTitle,
                    createdAt = now,
                    updatedAt = now,
                    totalInputTokens = parent.totalInputTokens,
                    totalOutputTokens = parent.totalOutputTokens,
                    totalCachedTokens = parent.totalCachedTokens,
                    totalCacheWriteTokens = parent.totalCacheWriteTokens,
                    requestCount = parent.requestCount,
                    lastInputTokens = parent.lastInputTokens,
                    projectId = parent.projectId,
                    modelSelectionJson = parent.modelSelectionJson,
                    workspaceSelectionJson = parent.workspaceSelectionJson,
                    conversationJson = parent.conversationJson,
                    workProjectId = parent.workProjectId,
                    compactionSummary = if (keepCompaction) parent.compactionSummary else "",
                    compactionBefore = if (keepCompaction) parent.compactionBefore else 0L,
                    // Filled in below once the copied rows have their new
                    // ids; insertSession runs before the copies exist.
                    compactionRetainedId = null,
                ),
            )
            for (row in copied) {
                val newId = UUID.randomUUID().toString()
                copiedIds[row.id] = newId
                db.dao().insertMessage(
                    row.copy(id = newId, sessionId = newSessionId),
                )
            }
            if (keepCompaction) {
                db.dao().setCompaction(newSessionId, parent.compactionSummary, parent.compactionBefore,
                    parent.compactionRetainedId?.let { copiedIds[it] })
            }
            val usageEvents = db.dao().usageEventsForSessionUpTo(parentSessionId, targetAssistant.createdAt)
            if (usageEvents.isNotEmpty()) {
                db.dao().insertUsageEvents(usageEvents.map { it.copy(rowId = 0, sessionId = newSessionId) })
            }
            newSessionId
        }
        runCatching { onSessionForked?.invoke(parentSessionId, newId) }
        return newId
    }

    /**
     * Drawer message search. Word mode hits the FTS4 index (every token must
     * appear, prefix-matched); fuzzy mode falls back to a substring LIKE that
     * also finds partial words, code fragments, and punctuation runs. Subagent
     * inner assistant rows stay out: they are not rendered in the main chat.
     */
    suspend fun searchRecallMessages(rawQuery: String, fuzzy: Boolean, limit: Int, offset: Int): List<MessageHit> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return emptyList()
        val pattern = ChatSearch.likePattern(query)
        val match = ChatSearch.ftsMatchQuery(query)
        val rows = if (fuzzy || match == null) db.dao().searchRecallLike(pattern, limit, offset)
            else db.dao().searchRecallFts(match, pattern, limit, offset)
        val sessions = db.dao().sessionsByIds(rows.map { it.sessionId }.distinct()).associateBy { it.id }
        return rows.map { row ->
            val session = sessions[row.sessionId]
            MessageHit(row.id, row.sessionId, session?.title.orEmpty(),
                if (row.role == Role.ASSISTANT.name) com.androidharness.app.core.response.RichResponse.plainText(row.text)
                else com.androidharness.app.core.response.UserMessageContent.visibleText(row.text), row.createdAt,
                ConversationConfig.decode(session?.conversationJson).kind)
        }
    }

    suspend fun searchMessages(rawQuery: String, fuzzy: Boolean, limit: Int = 80): List<MessageHit> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        val candidateLimit = (limit * 20).coerceIn(limit, 2000)
        val candidates: List<MessageEntity> = if (fuzzy) {
            db.dao().searchLike(ChatSearch.likePattern(q), candidateLimit)
        } else {
            val match = ChatSearch.ftsMatchQuery(q) ?: return emptyList()
            db.dao().searchFts(match, candidateLimit)
        }
        // Global Messages uses the same visible scope as Find in chat:
        // user + final assistant only, no tool/memory/harness duplicates.
        val rows = FindInChatSearch.filter(candidates, q, false, FindRoleFilter.ALL, candidateLimit, exactPhrase = fuzzy)
            .distinctBy { it.id }
            .distinctBy { Triple(it.sessionId, it.createdAt, FindInChatSearch.proseText(it)) }
            .take(limit)
        if (rows.isEmpty()) return emptyList()
        val matches = db.dao().sessionsByIds(rows.map { it.sessionId }.distinct()).associateBy { it.id }
        return rows.map { row ->
            MessageHit(
                messageId = row.id,
                sessionId = row.sessionId,
                sessionTitle = matches[row.sessionId]?.title.orEmpty(),
                // Snippet source is the same stripped prose that matched,
                // never the quoted Search result/memory/attachment dump.
                text = FindInChatSearch.proseText(row),
                createdAt = row.createdAt,
                kind = ConversationConfig.decode(matches[row.sessionId]?.conversationJson).kind,
                role = row.role,
            )
        }
    }

    /**
     * Find-in-conversation, newest hit first. Visible USER/ASSISTANT bodies
     * only by default in every session type; TOOL, thoughts, and activity
     * require explicit opt-in.
     */
    suspend fun searchMessagesInSession(
        sessionId: String,
        rawQuery: String,
        limit: Int = 200,
        includeToolsAndThoughts: Boolean = false,
        roleFilter: FindRoleFilter = FindRoleFilter.ALL,
    ): List<MessageHit> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        val candidateLimit = (limit * 5).coerceIn(limit, 1000)
        val match = ChatSearch.ftsMatchQuery(q)
        var rows = if (match == null) emptyList() else db.dao().searchFtsInSession(match, sessionId, candidateLimit)
        var hits = FindInChatSearch.filter(rows, q, includeToolsAndThoughts, roleFilter, limit)
        if (hits.isEmpty()) {
            rows = db.dao().searchLikeInSession(ChatSearch.likePattern(q), sessionId, candidateLimit)
            hits = FindInChatSearch.filter(rows, q, includeToolsAndThoughts, roleFilter, limit)
        }
        if (hits.isEmpty()) return emptyList()
        val session = db.dao().session(sessionId) ?: return emptyList()
        return hits.map { row ->
            MessageHit(
                messageId = row.id,
                sessionId = row.sessionId,
                sessionTitle = session.title,
                text = FindInChatSearch.searchableText(row, includeToolsAndThoughts),
                createdAt = row.createdAt,
                kind = ConversationConfig.decode(session.conversationJson).kind,
                role = row.role,
            )
        }
    }

    suspend fun addUsage(id: String, input: Long, output: Long, cached: Long, cacheWrite: Long = 0) {
        // Session totals feed the overall hit rate directly, so an
        // invalid provider count (cached > input, negatives) must not
        // push the rate past 100% or below 0%. Clamp at this single
        // storage boundary; per-request rows keep the raw counts and
        // validCacheUsage flags them unknown instead.
        val safeInput = input.coerceAtLeast(0)
        val safeCached = cached.coerceIn(0, safeInput)
        val safeWrite = cacheWrite.coerceIn(0, safeInput - safeCached)
        db.dao().addUsage(id, safeInput, output.coerceAtLeast(0), safeCached, safeWrite)
    }

    /** Per-model per-request usage row (powers the stats "By model" card). */
    suspend fun recordUsage(
        sessionId: String,
        providerName: String,
        model: String,
        input: Long,
        output: Long,
        cached: Long,
        cacheWrite: Long,
        turnId: String? = null,
        cacheReported: Boolean = false,
        cachePrices: com.androidharness.app.llm.ModelsDev.CachePrices? = null,
        diagnostics: com.androidharness.app.llm.CacheDiagnostics? = null,
        providerId: String? = null,
        providerKey: String? = null,
    ) {
        if (model.isBlank()) return
        // Re-sanitize at the storage boundary: only allowlisted labels and
        // bounded numbers may persist, whatever the caller handed over.
        val diag = diagnostics?.sanitized()
        val attribution = com.androidharness.app.llm.ModelsDev
            .attributionForWrite(providerId, providerKey)
        db.dao().insertUsageEvent(
            com.androidharness.app.data.db.UsageEventEntity(
                sessionId = sessionId,
                providerName = providerName,
                model = model,
                inputTokens = input,
                outputTokens = output,
                cachedTokens = cached,
                cacheWriteTokens = cacheWrite,
                turnId = turnId,
                cacheReported = cacheReported,
                inputPrice = cachePrices?.input,
                cacheReadPrice = cachePrices?.read,
                cacheWritePrice = cachePrices?.write,
                protocol = diag?.protocol,
                cacheClass = diag?.cacheClass,
                firstDiff = diag?.firstDiff,
                outputPrice = diag?.outputPrice ?: cachePrices?.output?.takeIf { it.isFinite() && it >= 0 },
                downgradeLevel = diag?.downgradeLevel ?: 0,
                attemptKind = diag?.attemptKind,
                cacheIdentity = diag?.identityDetail,
                // Stable attribution (v33), sanitized at the storage
                // boundary like diagnostics: junk becomes unknown.
                providerId = attribution.providerId,
                providerKey = attribution.providerKey,
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    /**
     * One-time-per-name legacy attribution backfill (v33): freeze the
     * stable provider id/key onto rows that stored only a display
     * name, where that name resolves unambiguously against the
     * currently configured providers. Ambiguous, renamed, or deleted
     * names are left NULL (unknown) and re-checked on the next start,
     * so re-adding a provider can still attribute its old rows.
     * Idempotent and attribution-only: the DAO update touches rows
     * missing both fields and sets nothing else, so token counts,
     * prices, and message history bytes never change. Returns rows
     * updated.
     */
    suspend fun backfillProviderAttribution(
        providers: List<com.androidharness.app.llm.ProviderConfig>,
    ): Int {
        if (providers.isEmpty()) return 0
        var updated = 0
        for (name in db.dao().unattributedProviderNames()) {
            val attribution = com.androidharness.app.llm.ModelsDev
                .attributionForDisplayName(name, providers)
            if (attribution.isUnknown) continue
            updated += db.dao().backfillProviderAttribution(
                name, attribution.providerId, attribution.providerKey,
            )
        }
        return updated
    }

    fun usageEventsFor(sessionId: String) = db.dao().usageEventsForSession(sessionId)

    /** Per-model usage breakdown for a single session. */
    fun usageByModelFor(sessionId: String): Flow<List<com.androidharness.app.data.db.ModelUsagePojo>> =
        db.dao().usageByModelForSession(sessionId)

    /** Attach measured counts to their tool call so completed activity survives reopening. */
    suspend fun recordToolCodeChange(sessionId: String, turnId: String, callId: String,
        path: String, added: Long, removed: Long) = db.withTransaction {
        for (row in db.dao().toolMessagesForTurn(sessionId, turnId)) {
            val calls = runCatching { json.decodeFromString(toolCallList, row.toolCallsJson) }.getOrNull() ?: continue
            if (calls.none { it.id == callId }) continue
            val change = com.androidharness.app.core.ToolCodeChange(path,
                added.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), removed.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            val updated = calls.map { call -> if (call.id != callId) call else call.copy(
                codeChanges = call.codeChanges.filterNot { it.path == path } + change) }
            val encoded = json.encodeToString(toolCallList, updated)
            if (encoded.length <= MAX_PERSISTED_FIELD_CHARS) db.dao().updateToolCalls(row.id, encoded)
            break
        }
    }

    /** Per-file line-change stat from one editing tool call (chat "+N −M" chips). */
    suspend fun recordFileEdit(
        sessionId: String,
        turnId: String,
        relPath: String,
        added: Long,
        removed: Long,
        activityId: String = UUID.randomUUID().toString(),
        countForUsage: Boolean = true,
    ) {
        db.withTransaction {
            db.dao().insertFileEdit(
                com.androidharness.app.data.db.FileEditEntity(
                    sessionId = sessionId,
                    turnId = turnId,
                    relPath = relPath,
                    added = added,
                    removed = removed,
                    createdAt = System.currentTimeMillis(),
                )
            )
            if (countForUsage) recordCodeActivity(sessionId, relPath, added, removed, activityId)
        }
    }

    suspend fun recordCodeActivity(sessionId: String, path: String, added: Long, removed: Long, activityId: String) {
        require(added >= 0 && removed >= 0)
        if ((added == 0L && removed == 0L) || !CodeFilePolicy.counts(path)) return
        db.dao().insertCodeActivity(com.androidharness.app.data.db.CodeActivityEntity(
            CodeFilePolicy.digest(activityId), CodeFilePolicy.fileKey(sessionId, path), added, removed, System.currentTimeMillis()))
    }

    fun codeActivityBetween(since: Long, until: Long) = db.dao().codeActivityBetween(since, until)

    /** Per-turn file-edit stats for one session, oldest first. */
    fun fileEditsFor(sessionId: String): Flow<List<com.androidharness.app.data.db.FileEditEntity>> =
        db.dao().fileEditsFlow(sessionId)

    /**
     * Cumulative per-file changes for one session, the GitHub-style
     * "Files changed" view. Room invalidates this flow on writes, so the UI
     * updates live while the agent works.
     */
    fun fileChangesFor(
        sessionId: String,
    ): Flow<List<com.androidharness.app.data.db.SessionFileChangeEntity>> =
        db.dao().sessionFileChangesFlow(sessionId)

    /**
     * Records one modification of [relPath] against the session's change set.
     *
     * Rows accumulate: the first event fixes the baseline (gzipped pre-content,
     * or an empty baseline when the file is new), later events only add to the
     * line counters and refresh status. A deletion keeps its baseline so the
     * removal stays diffable; re-creating the path clears the deleted flag.
     *
     * @param existedBefore whether the file existed before this call; a known
     *   false (file was absent) diffs against an empty baseline, while an
     *   unknown oversized pre-state (null [beforeText], true flag) records
     *   counters but no baseline ("diff unavailable" in the UI)
     */
    suspend fun recordFileChange(
        sessionId: String,
        relPath: String,
        added: Long,
        removed: Long,
        existedBefore: Boolean,
        existsAfter: Boolean,
        beforeText: String?,
    ) {
        val baselineKnown = !existedBefore || beforeText != null
        if (!baselineKnown && existsAfter && added == 0L && removed == 0L) return

        val existing = db.dao().sessionFileChange(sessionId, relPath)
        val now = System.currentTimeMillis()
        val merged = if (existing == null) {
            com.androidharness.app.data.db.SessionFileChangeEntity(
                sessionId = sessionId,
                relPath = relPath,
                added = added,
                removed = removed,
                isNew = !existedBefore,
                isDeleted = existedBefore && !existsAfter,
                baseGzip = if (existedBefore && beforeText != null) gzip(beforeText) else null,
                hasBase = baselineKnown,
                updatedAt = now,
            )
        } else {
            existing.copy(
                added = existing.added + added,
                removed = existing.removed + removed,
                // Re-creating a previously deleted path flips it back to modified.
                isDeleted = if (!existedBefore) false else !existsAfter,
                baseGzip = existing.baseGzip ?: if (existedBefore && beforeText != null) gzip(beforeText) else null,
                hasBase = existing.hasBase || baselineKnown,
                updatedAt = now,
            )
        }
        db.dao().upsertSessionFileChange(merged)
    }

    private fun gzip(text: String): ByteArray {
        val bos = java.io.ByteArrayOutputStream(text.length / 2 + 64)
        java.util.zip.GZIPOutputStream(bos).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return bos.toByteArray()
    }

    private fun gunzip(bytes: ByteArray): String =
        java.util.zip.GZIPInputStream(bytes.inputStream()).use { it.bufferedReader(Charsets.UTF_8).readText() }

    /** Per-turn "+N −M" rows for the undo preview. */
    suspend fun fileEditsForTurns(
        sessionId: String,
        turnIds: List<String>,
    ): List<com.androidharness.app.data.db.FileEditEntity> =
        if (turnIds.isEmpty()) emptyList() else db.dao().fileEditsForTurns(sessionId, turnIds)

    /** Drops the "+N −M" chips of turns whose messages a rewind removed. */
    suspend fun deleteFileEditsForTurns(sessionId: String, turnIds: List<String>) {
        if (turnIds.isNotEmpty()) db.dao().deleteFileEditsForTurns(sessionId, turnIds)
    }

    /**
     * After a rewind restores [relPath], recompute its cumulative change row
     * against the session baseline so the "+N −M" badges and the Files-changed
     * diffs reflect the actual restored state instead of stale counters.
     */
    suspend fun refreshFileChangeAfterRewind(
        sessionId: String,
        relPath: String,
        existsAfter: Boolean,
        currentText: String?,
    ) {
        val existing = db.dao().sessionFileChange(sessionId, relPath) ?: return
        if (!existing.hasBase) return
        if (existsAfter && currentText == null) {
            // Content too large to read now, keep counters, fix status only.
            db.dao().upsertSessionFileChange(existing.copy(isDeleted = false, updatedAt = System.currentTimeMillis()))
            return
        }
        val base = if (existing.isNew || existing.baseGzip == null) "" else gunzip(existing.baseGzip!!)
        val current = if (existsAfter) currentText.orEmpty() else ""
        val (added, removed) = com.androidharness.app.core.Diff.lineCounts(base, current)
        db.dao().upsertSessionFileChange(
            existing.copy(
                added = added.toLong(),
                removed = removed.toLong(),
                isDeleted = !existsAfter,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** Per-(provider, model) token totals since [since] (epoch ms; 0 = lifetime). */
    fun usageByModelSince(since: Long): Flow<List<com.androidharness.app.data.db.ModelUsagePojo>> =
        db.dao().usageByModelSince(since)

    /** Stats windows use each request's date, independently of chat activity. */
    fun statsUsageBetween(since: Long, until: Long): Flow<List<com.androidharness.app.data.db.StatsUsagePojo>> =
        db.dao().statsUsageBetween(since, until)

    /** Raw usage rows in a window for weighted cache/cost aggregation. */
    fun usageEventsBetween(since: Long, until: Long): Flow<List<com.androidharness.app.data.db.UsageEventEntity>> =
        db.dao().usageEventsBetween(since, until)

    suspend fun setCompaction(sessionId: String, summary: String, before: Long, retainedId: String? = null) {
        db.dao().setCompaction(sessionId, summary, before, retainedId)
    }

    fun answerVersions(sessionId: String) = db.dao().chatAnswerVersions(sessionId)

    fun latestAnswerVersions(sessionId: String) = answerVersionsForTurn(sessionId, null)

    fun answerVersionsForTurn(sessionId: String, turnId: String?) = combine(db.dao().messagesFlow(sessionId), answerVersions(sessionId)) { rows, versions ->
        val index = rows.indexOfLast { it.role == Role.USER.name && (turnId == null || it.turnId == turnId) }
        if (index < 0) emptyList() else {
            val group = com.androidharness.app.core.ChatTurnActions.answerVersionKey(rows.getOrNull(index - 1)?.id, rows[index].text)
            versions.filter { it.groupKey == group }
        }
    }

    suspend fun answerVersionPreview(sessionId: String, versionId: String): List<ChatMessage> = kotlinx.coroutines.withContext(Dispatchers.Default) {
        val version = requireNotNull(db.dao().chatAnswerVersion(sessionId, versionId)) { "This answer version is unavailable." }
        json.decodeFromString(ListSerializer(MessageEntity.serializer()), version.messagesJson).map { it.toChatMessageCached() }
    }

    /** Called under RunManager's workspace gate before a Chat retry removes the current answer. */
    suspend fun archiveChatAnswer(sessionId: String, userMessageId: String) = db.withTransaction {
        val session = requireNotNull(db.dao().session(sessionId))
        check(ConversationConfig.decode(session.conversationJson).isChat)
        val rows = db.dao().messages(sessionId)
        val index = rows.indexOfLast { it.role == Role.USER.name }
        check(index >= 0 && rows[index].id == userMessageId) { "Only the latest answer can be versioned." }
        val tail = rows.drop(index)
        if (tail.none { it.role == Role.ASSISTANT.name && it.text.isNotBlank() }) return@withTransaction
        val group = com.androidharness.app.core.ChatTurnActions.answerVersionKey(rows.getOrNull(index - 1)?.id, rows[index].text)
        db.dao().insertChatAnswerVersion(com.androidharness.app.data.db.ChatAnswerVersionEntity(
            id = userMessageId, sessionId = sessionId, groupKey = group,
            messagesJson = json.encodeToString(ListSerializer(MessageEntity.serializer()), tail), createdAt = rows[index].createdAt,
        ))
    }

    suspend fun selectChatAnswer(sessionId: String, expectedUserId: String, versionId: String) {
        db.withTransaction {
            val rows = db.dao().messages(sessionId)
            val index = rows.indexOfLast { it.role == Role.USER.name }
            check(index >= 0 && rows[index].id == expectedUserId) { "The conversation changed. Try again." }
            val group = com.androidharness.app.core.ChatTurnActions.answerVersionKey(rows.getOrNull(index - 1)?.id, rows[index].text)
            val version = requireNotNull(db.dao().chatAnswerVersion(sessionId, versionId)) { "This answer version is unavailable." }
            check(version.groupKey == group)
            val restored = json.decodeFromString(ListSerializer(MessageEntity.serializer()), version.messagesJson)
            check(restored.isNotEmpty() && restored.first().role == Role.USER.name && restored.all { it.sessionId == sessionId })
            archiveChatAnswer(sessionId, expectedUserId)
            check(db.dao().deleteMessagesFrom(sessionId, expectedUserId) > 0)
            restored.forEach { db.dao().insertMessage(it) }
        }
        // The restored tail replaces the previous one; any stored
        // keepalive prefix still describes the replaced messages.
        onSessionHistoryTruncated?.invoke(sessionId)
    }

    suspend fun clearMessages(sessionId: String) {
        val originals = originalNames(sessionId)
        db.dao().deleteChatAnswerVersions(sessionId)
        db.dao().deleteMessages(sessionId)
        db.dao().deleteCheckpoints(sessionId)
        db.dao().setCompaction(sessionId, "", 0, null)
        removeUnreferencedOriginals(originals)
        onSessionHistoryTruncated?.invoke(sessionId)
    }

    /**
     * Deletes [messageId] and everything after it. The compaction summary
     * is kept when the truncation point is at or after the compaction
     * boundary, because the summary only covers earlier messages and none
     * of them are being removed; clearing it forced a fresh cold summary
     * of the same history on the next send. A truncation before the
     * boundary deletes summarized history, so the summary is cleared.
     * Used when editing a past message: the conversation is truncated
     * there and resent.
     */
    /**
     * One-tap policy-block recovery: drops the newest tool result's
     * content (the usual filter trigger) and returns true, or false
     * when nothing is left to drop — the caller must not resend the
     * unchanged history in that case. Keepalive/side context are
     * purged via [onSessionHistoryTruncated] so no stored prefix can
     * replay the filtered bytes.
     */
    suspend fun dropLastToolResult(sessionId: String): Boolean {
        val target = lastDroppableToolResult(messages(sessionId)) ?: return false
        val updated = db.dao().dropToolResultContent(
            sessionId, target.id!!, DROPPED_TOOL_RESULT_TEXT)
        if (updated == 0) return false
        // The decoded-message cache keys on id + tool JSON, not text,
        // so the dropped content would otherwise keep being served.
        clearMessageCache()
        onSessionHistoryTruncated?.invoke(sessionId)
        return true
    }

    suspend fun truncateFrom(sessionId: String, messageId: String) {
        db.withTransaction {
            val session = db.dao().session(sessionId)
            val truncationAt = db.dao().messagePosition(sessionId, messageId)?.createdAt
            check(db.dao().deleteMessagesFrom(sessionId, messageId) > 0) { "Message no longer exists in this chat" }
            val keepSummary = session != null && truncationAt != null &&
                com.androidharness.app.agent.AutoCompaction.keepSummaryOnTruncate(
                    session.compactionBefore, truncationAt)
            if (!keepSummary) {
                db.dao().setCompaction(sessionId, "", 0, null)
            } else if (session?.compactionRetainedId?.let { !db.dao().messageExists(it) } == true) {
                // The frozen boundary message was truncated away; keep the
                // summary on the legacy timestamp slice rather than a
                // dangling id.
                db.dao().setCompaction(sessionId, session.compactionSummary, session.compactionBefore, null)
            }
        }
        // The removed tail must not survive in the stored keepalive
        // prefix or side context: cancel+purge before any ping can
        // replay (and bill) deleted messages. A following resend
        // re-arms keepalive from its own main turn.
        onSessionHistoryTruncated?.invoke(sessionId)
    }

    /**
     * Removes blank "New chat" sessions the user has left. Changing a model or
     * setting on a fresh chat saves it before any message is sent, so without
     * this every visit to a new chat could leave another empty row in the
     * sidebar. Only chats still carrying a default title, with no messages and
     * no unsent draft, are removed; [keep] protects the open and running ones.
     */
    suspend fun pruneUntouchedChats(keep: Set<String>, defaultTitles: Set<String>): Int {
        // A project's numbered names ("ALPHA 3") count as default titles for its own chats.
        val patterns = HashMap<String, String?>()
        suspend fun seriesTitle(session: SessionEntity): Boolean {
            val projectId = session.workProjectId ?: return false
            val pattern = if (projectId in patterns) patterns[projectId]
                else db.dao().workProject(projectId)?.chatNamePattern.also { patterns[projectId] = it }
            return pattern != null && com.androidharness.app.core.ChatSeries.numberOf(pattern, session.title) != null
        }
        val targets = db.dao().untouchedSessions().filter { session ->
            session.id !in keep && (session.title.trim() in defaultTitles || seriesTitle(session)) &&
                ConversationConfig.decode(session.conversationJson).draftText.isBlank()
        }
        deleteSessions(targets)
        return targets.size
    }

    suspend fun deleteSession(session: SessionEntity) = deleteSessions(listOf(session))

    /** Deletes every chat and its images, then shrinks the database file. Returns how many chats were removed. */
    suspend fun deleteAllSessions(): Int {
        val all = db.dao().allSessions()
        deleteSessions(all)
        withContext(Dispatchers.IO) {
            runCatching {
                val sql = db.openHelper.writableDatabase
                sql.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
                sql.execSQL("VACUUM")
            }
        }
        return all.size
    }

    /** Delete the selected histories together, then collect images no remaining chat uses. */
    suspend fun deleteSessions(sessions: List<SessionEntity>) {
        val targets = sessions.distinctBy { it.id }
        if (targets.isEmpty()) return
        val names = targets.map { originalNames(it.id) }
        val originals = if (names.any { it == null }) null else names.filterNotNull().flatten().toSet()
        db.withTransaction {
            targets.forEach { session ->
                db.dao().deleteChatAnswerVersions(session.id)
                db.dao().deleteSavedAnswers(session.id)
                db.dao().deleteMessages(session.id)
                db.dao().deleteCheckpoints(session.id)
                db.dao().deleteUsageEvents(session.id)
                db.dao().deleteFileEdits(session.id)
                db.dao().deleteSessionFileChanges(session.id)
                db.dao().deleteSession(session)
            }
        }
        removeUnreferencedOriginals(originals)
        onSessionsDeleted?.invoke(targets.map { it.id })
    }

    /** Branches and saved answer versions can share image references. */
    private suspend fun originalNames(sessionId: String): Set<String>? {
        if (images == null) return null
        return try {
            val rows = db.dao().messages(sessionId) + db.dao().chatAnswerVersions(sessionId).first().flatMap {
                json.decodeFromString(ListSerializer(MessageEntity.serializer()), it.messagesJson)
            }
            rows.flatMap { json.decodeFromString(imageList, it.imagesJson).map(ImageRef::name) }.toSet()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    private suspend fun removeUnreferencedOriginals(candidates: Set<String>?) {
        if (images == null || candidates.isNullOrEmpty()) return
        // If any saved data cannot be inspected, retain the originals rather
        // than risking a reference in another chat or answer version.
        try {
            val used = db.dao().allSessionIds().flatMap { id ->
                originalNames(id) ?: error("Could not inspect chat images")
            }.toSet()
            (candidates - used).forEach { name ->
                images.deleteOriginal(name)
                images.deleteChatZoom(name)
                images.deleteVisionDescriptions(name)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* Keep originals if reference checking fails. */ }
    }

    private fun MessageEntity.toChatMessageCached(): ChatMessage = synchronized(messageCache) {
        messageCache[id]?.takeIf { it.toolCallsJson == toolCallsJson && it.generationJson == generationJson }?.message
            ?: toChatMessage().also { decoded ->
                val weight = text.length + thinking.length + (toolCallsJson?.length ?: 0) + (generationJson?.length ?: 0) +
                    imagesJson.length + (artifactJson?.length ?: 0)
                messageCache.remove(id)?.let { messageCacheChars -= it.weightChars }
                if (weight <= MAX_MESSAGE_CACHE_CHARS) {
                    messageCache[id] = CachedMessage(toolCallsJson, generationJson, decoded, weight)
                    messageCacheChars += weight
                    val iterator = messageCache.entries.iterator()
                    while ((messageCacheChars > MAX_MESSAGE_CACHE_CHARS || messageCache.size > 512) && iterator.hasNext()) {
                        val eldest = iterator.next()
                        if (eldest.key == id) break
                        messageCacheChars -= eldest.value.weightChars
                        iterator.remove()
                    }
                }
            }
    }

    private fun MessageEntity.toChatMessage(): ChatMessage = ChatMessage(
        role = runCatching { Role.valueOf(role) }.getOrDefault(Role.USER),
        text = text,
        toolCalls = runCatching {
            json.decodeFromString(toolCallList, toolCallsJson)
        }.getOrDefault(emptyList()),
        toolCallId = toolCallId,
        toolName = toolName,
        isError = isError,
        thinking = thinking,
        thinkingMs = thinkingMs,
        outputTokens = outputTokens,
        generationMs = generationMs,
        firstTokenMs = firstTokenMs,
        streamMs = streamMs,
        generation = com.androidharness.app.core.GenerationMetadata.decode(generationJson),
        artifact = com.androidharness.app.artifacts.ChatArtifact.decode(artifactJson),
        images = runCatching {
            json.decodeFromString(imageList, imagesJson)
        }.getOrDefault(emptyList()),
        turnId = turnId,
        id = id,
        createdAt = createdAt,
    )
}
