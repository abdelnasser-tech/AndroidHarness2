package com.androidharness.app.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

@Serializable
data class TodoItem(
    val content: String,
    val status: Status = Status.PENDING,
    val reason: String = "",
    val owner: String = "",
    val nextAction: String = "",
    /** Fresh turns this complete blocked item has carried without reassertion. */
    val blockedTurnsCarried: Int = 0,
    /** Last explicit assertion or lifecycle downgrade, epoch millis; 0 for legacy rows. */
    val updatedAt: Long = 0,
    /**
     * Completed work represented by the list snapshot that parked this item.
     * It survives archival so a parked-only list can say "29 completed,
     * 3 waiting" instead of the misleading raw active count "0/3".
     */
    val completedWorkCount: Int = 0,
) {
    fun normalizedKey(): String = content.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun clean(value: String): String =
        value.trim().replace(Regex("\\s+"), " ").take(MAX_METADATA_CHARS)

    /** Canonical stored form: trimmed metadata, accountable blocked only. */
    fun sanitized(): TodoItem {
        val cleanReason = clean(reason)
        val cleanOwner = clean(owner)
        val cleanNext = clean(nextAction)
        val cleanStatus = if (status == Status.BLOCKED &&
            (cleanReason.isBlank() || cleanOwner.isBlank() || cleanNext.isBlank())) {
            Status.DEFERRED
        } else status
        return copy(
            content = content.trim(),
            status = cleanStatus,
            reason = if (cleanStatus.parked) cleanReason else "",
            owner = if (cleanStatus.parked) cleanOwner else "",
            nextAction = if (cleanStatus.parked) cleanNext else "",
            blockedTurnsCarried = if (cleanStatus == Status.BLOCKED) {
                blockedTurnsCarried.coerceAtLeast(0)
            } else 0,
            updatedAt = updatedAt.coerceAtLeast(0),
            completedWorkCount = if (cleanStatus.parked) completedWorkCount.coerceAtLeast(0) else 0,
        )
    }

    /** Blocked only with an accountable gate; otherwise it is deferred. */
    fun normalizedBlocked(): TodoItem = sanitized()

    @Serializable
    enum class Status {
        PENDING, IN_PROGRESS, COMPLETED, BLOCKED, DEFERRED;

        /** Work the agent can still do now; an open item keeps the turn and the goal unclosed. */
        val open: Boolean get() = this == PENDING || this == IN_PROGRESS

        /** Parked on purpose: blocked on something external, or deferred to later. */
        val parked: Boolean get() = this == BLOCKED || this == DEFERRED
    }

    companion object {
        const val MAX_METADATA_CHARS = 240
    }
}

/**
 * Session-scoped task list the agent maintains via the todo_write tool.
 *
 * The store is app-global but OWNED: [beginRun] claims it for the session
 * starting a run, so one chat's list never shows in another (the UI only
 * shows todos whose owner is the open session). Lists persist per session
 * (in memory, and on disk when [directory] is given), so open or blocked
 * work survives into the next run and the next process instead of being
 * cleared at run start. At a new user request, completed and open items
 * from the prior request are archived out of the active list and counts;
 * only blocked and deferred items carry over, and the agent keeps one
 * only by restating it in the fresh list for the new request. Archival
 * happens only at that turn boundary, never mid-turn, so the todo state
 * in the prompt tail stays stable while a turn runs.
 *
 * A complete blocked item gets one fresh turn to be reasserted. [beginRun]
 * increments [TodoItem.blockedTurnsCarried]; an explicit fresh-list
 * restatement resets it, omission drops the item, and turn end (or the
 * next run boundary after a crash) downgrades an unreasserted carried
 * blocked item to deferred. Compaction does not touch this store, and a
 * repeated identical write mid-turn preserves timestamps and carry state.
 */
class TodoStore(
    private val directory: File? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val cache = mutableMapOf<String, List<TodoItem>>()
    /** Completed contents archived at the last turn boundary, per session. */
    private val archivedCompleted = mutableMapOf<String, Set<String>>()

    private val _todos = MutableStateFlow<List<TodoItem>>(emptyList())
    val todos: StateFlow<List<TodoItem>> = _todos

    private val _owner = MutableStateFlow<String?>(null)
    val owner: StateFlow<String?> = _owner

    /** True while the shown list was carried over from an earlier run, until the agent rewrites it. */
    private val _carriedOver = MutableStateFlow(false)
    val carriedOver: StateFlow<Boolean> = _carriedOver

    /**
     * Run start claims the store for [sessionId] and re-injects that
     * session's unfinished list. Switching chats drops the previous
     * session's list from view but keeps it saved under its own session.
     */
    fun beginRun(sessionId: String) {
        synchronized(lock) {
            val saved = loadLocked(sessionId)
            archivedCompleted[sessionId] = saved
                .filter { it.status == TodoItem.Status.COMPLETED }
                .map { it.normalizedKey() }.toSet()
            val kept = archiveForNewRequest(saved, incrementCarried = true, now = now())
            if (kept != saved) saveLocked(sessionId, kept)
            _todos.value = kept
            _carriedOver.value = kept.isNotEmpty()
            _owner.value = sessionId
        }
    }

    /**
     * Turn end: incomplete blocked gates and carried blocked items that
     * were not reasserted in the fresh list downgrade to deferred. Works
     * for a non-owner session too, so a concurrent chat cannot strand its
     * blocked items by stealing the visible owner slot.
     */
    fun endRun(sessionId: String) {
        synchronized(lock) {
            val current = if (_owner.value == sessionId) _todos.value else loadLocked(sessionId)
            val downgraded = downgradeAtTurnEnd(current, now())
            if (downgraded != current) {
                if (_owner.value == sessionId) _todos.value = downgraded
                saveLocked(sessionId, downgraded)
            }
        }
    }

    /**
     * Loads [sessionId]'s saved list for viewing when no other session
     * owns the store, so reopening a chat after a restart shows its
     * parked work. Never steals the store from a running session and
     * never increments carry age: viewing is not a fresh turn.
     */
    fun restore(sessionId: String) {
        synchronized(lock) {
            val current = _owner.value
            if (current != null && current != sessionId) return
            val saved = loadLocked(sessionId)
            archivedCompleted[sessionId] = saved
                .filter { it.status == TodoItem.Status.COMPLETED }
                .map { it.normalizedKey() }.toSet()
            val kept = archiveForNewRequest(saved)
            if (kept != saved) saveLocked(sessionId, kept)
            _todos.value = kept
            _carriedOver.value = false
            _owner.value = sessionId
        }
    }

    /** The saved list for [sessionId], without claiming the store. */
    fun todosFor(sessionId: String): List<TodoItem> = synchronized(lock) {
        if (_owner.value == sessionId) _todos.value else loadLocked(sessionId)
    }

    /**
     * Replaces the whole active list (never merges or appends) and
     * returns what was stored. Overflow past [MAX_ACTIVE_ITEMS] archives
     * the oldest completed items first, keeping the most recent ones.
     * When [sessionId] names a session other than the visible owner, the
     * list is stored under that session without stealing the pill.
     */
    fun setAll(items: List<TodoItem>, sessionId: String? = null): List<TodoItem> =
        synchronized(lock) {
            val target = sessionId ?: _owner.value
            val previous = when {
                target == null -> _todos.value
                target == _owner.value -> _todos.value
                else -> loadLocked(target)
            }
            val archived = target?.let { archivedCompleted[it] }.orEmpty()
            val fresh = if (archived.isNotEmpty() &&
                items.any { it.status != TodoItem.Status.COMPLETED }) {
                items.filterNot {
                    it.status == TodoItem.Status.COMPLETED && it.normalizedKey() in archived
                }
            } else items
            val deduped = dedupeNormalized(fresh)
            val previousByKey = previous.associateBy { it.normalizedKey() }
            val completedInSnapshot = deduped.count { it.status == TodoItem.Status.COMPLETED }
            val stamp = now()
            val asserted = deduped.map { item ->
                val prior = previousByKey[item.normalizedKey()]
                val sameAssertion = prior != null &&
                    prior.status == item.status &&
                    prior.reason == item.reason &&
                    prior.owner == item.owner &&
                    prior.nextAction == item.nextAction
                val reassertedCarried = sameAssertion &&
                    (prior.blockedTurnsCarried > 0 ||
                        (target == _owner.value && _carriedOver.value))
                item.copy(
                    content = if (sameAssertion) prior.content else item.content,
                    blockedTurnsCarried = 0,
                    updatedAt = if (sameAssertion && !reassertedCarried) {
                        prior.updatedAt
                    } else stamp,
                    completedWorkCount = if (item.status.parked) {
                        maxOf(item.completedWorkCount, prior?.completedWorkCount ?: 0,
                            completedInSnapshot)
                    } else 0,
                ).sanitized()
            }
            val capped = capActive(asserted)
            if (target == null || target == _owner.value) {
                _todos.value = capped
                _carriedOver.value = false
                target?.let { saveLocked(it, capped) }
            } else if (_owner.value == null) {
                _owner.value = target
                _todos.value = capped
                _carriedOver.value = false
                saveLocked(target, capped)
            } else {
                saveLocked(target, capped)
            }
            capped
        }

    companion object {
        /** Active list cap: enough for one request, never a history scroll. */
        const val MAX_ACTIVE_ITEMS = 12

        /** One row per normalized content; the last assertion wins in place. */
        fun dedupeNormalized(items: List<TodoItem>): List<TodoItem> {
            val byKey = LinkedHashMap<String, TodoItem>()
            for (item in items) {
                val clean = item.sanitized()
                if (clean.content.isBlank()) continue
                byKey[clean.normalizedKey()] = clean
            }
            return byKey.values.toList()
        }

        /**
         * Prior-request archival: only parked items carry into a new
         * request. With [incrementCarried], a complete blocked item ages
         * by one fresh turn; one already aged and still unreasserted
         * expires to deferred instead of staying blocked forever.
         */
        fun archiveForNewRequest(
            items: List<TodoItem>,
            incrementCarried: Boolean = false,
            now: Long = 0,
        ): List<TodoItem> {
            val deduped = dedupeNormalized(items)
            val completed = deduped.count { it.status == TodoItem.Status.COMPLETED }
            val parked = deduped.filter { it.status.parked }.map { item ->
                val withCompleted = item.copy(
                    completedWorkCount = maxOf(item.completedWorkCount, completed))
                when {
                    withCompleted.status != TodoItem.Status.BLOCKED ->
                        withCompleted.copy(blockedTurnsCarried = 0)
                    !incrementCarried -> withCompleted
                    withCompleted.blockedTurnsCarried >= 1 -> withCompleted.copy(
                        status = TodoItem.Status.DEFERRED,
                        blockedTurnsCarried = 0,
                        updatedAt = if (now > 0) now else withCompleted.updatedAt,
                    )
                    else -> withCompleted.copy(
                        blockedTurnsCarried = withCompleted.blockedTurnsCarried + 1)
                }.sanitized()
            }
            return capActive(parked)
        }

        /** Turn-end lifecycle: incomplete or unreasserted carried blocked downgrades. */
        fun downgradeAtTurnEnd(items: List<TodoItem>, now: Long = 0): List<TodoItem> =
            dedupeNormalized(items).map { item ->
                if (item.status == TodoItem.Status.BLOCKED && item.blockedTurnsCarried >= 1) {
                    item.copy(
                        status = TodoItem.Status.DEFERRED,
                        blockedTurnsCarried = 0,
                        updatedAt = if (now > 0) now else item.updatedAt,
                    ).sanitized()
                } else item
            }

        /**
         * Caps [items] at [MAX_ACTIVE_ITEMS], archiving oldest completed
         * items first. Callers that must not lose open work reject a list
         * whose non-completed items alone exceed the cap before storing.
         */
        fun capActive(items: List<TodoItem>): List<TodoItem> {
            if (items.size <= MAX_ACTIVE_ITEMS) return items
            var excess = items.size - MAX_ACTIVE_ITEMS
            val kept = items.filter { item ->
                if (excess > 0 && item.status == TodoItem.Status.COMPLETED) {
                    excess--
                    false
                } else true
            }
            return if (kept.size <= MAX_ACTIVE_ITEMS) kept else kept.take(MAX_ACTIVE_ITEMS)
        }

        /** Legacy name kept for callers: incomplete blocked gates downgrade. */
        fun downgradeIncompleteBlocked(items: List<TodoItem>): List<TodoItem> =
            dedupeNormalized(items)
    }

    private fun loadLocked(sessionId: String): List<TodoItem> {
        cache[sessionId]?.let { return it }
        val file = directory?.let { file(it, sessionId) }
        val loaded = if (file != null && file.exists()) {
            runCatching { json.decodeFromString<List<TodoItem>>(file.readText()) }
                .getOrDefault(emptyList())
        } else emptyList()
        // Legacy JSON has no carry/completed fields; defaults fill them.
        // Sanitize on load so an incomplete blocked row can never
        // resurrect as blocked after a restart.
        val clean = dedupeNormalized(loaded)
        cache[sessionId] = clean
        return clean
    }

    private fun saveLocked(sessionId: String, items: List<TodoItem>) {
        cache[sessionId] = items
        val dir = directory ?: return
        // Persistence must never fail the tool call that updated the list.
        runCatching {
            dir.mkdirs()
            val target = file(dir, sessionId)
            val tmp = File(dir, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(json.encodeToString(items).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            check(tmp.renameTo(target)) { "Could not save the task list" }
        }
    }

    private fun file(dir: File, sessionId: String): File {
        val name = if (sessionId.matches(Regex("[a-zA-Z0-9-]+"))) sessionId
            else MessageDigest.getInstance("SHA-256")
                .digest(sessionId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        return File(dir, "$name.json")
    }
}
