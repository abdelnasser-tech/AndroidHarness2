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
) {
    /** Blocked only with an accountable gate; otherwise it is deferred. */
    fun normalizedBlocked(): TodoItem =
        if (status == Status.BLOCKED &&
            (reason.isBlank() || owner.isBlank() || nextAction.isBlank())) {
            copy(status = Status.DEFERRED)
        } else this

    @Serializable
    enum class Status {
        PENDING, IN_PROGRESS, COMPLETED, BLOCKED, DEFERRED;

        /** Work the agent can still do now; an open item keeps the turn and the goal unclosed. */
        val open: Boolean get() = this == PENDING || this == IN_PROGRESS

        /** Parked on purpose: blocked on something external, or deferred to later. */
        val parked: Boolean get() = this == BLOCKED || this == DEFERRED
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
 */
class TodoStore(private val directory: File? = null) {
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
                .map { it.content.trim().lowercase() }.toSet()
            val kept = archiveForNewRequest(saved)
            if (kept != saved) saveLocked(sessionId, kept)
            _todos.value = kept
            _carriedOver.value = kept.isNotEmpty()
            _owner.value = sessionId
        }
    }

    /** Turn end: downgrade blocked items lacking reason/owner/next. */
    fun endRun(sessionId: String) {
        synchronized(lock) {
            if (_owner.value != sessionId) return
            val downgraded = downgradeIncompleteBlocked(_todos.value)
            if (downgraded != _todos.value) {
                _todos.value = downgraded
                saveLocked(sessionId, downgraded)
            }
        }
    }

    /**
     * Loads [sessionId]'s saved list for viewing when no other session
     * owns the store, so reopening a chat after a restart shows its
     * parked work. Never steals the store from a running session.
     */
    fun restore(sessionId: String) {
        synchronized(lock) {
            val current = _owner.value
            if (current != null && current != sessionId) return
            val saved = loadLocked(sessionId)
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
     */
    fun setAll(items: List<TodoItem>): List<TodoItem> {
        // Fresh list per request, enforced not just prompted: completed
        // items restated verbatim from the archived prior request are
        // history, not this request's work, and are dropped when the new
        // list also carries current work.
        val archived = synchronized(lock) { _owner.value?.let { archivedCompleted[it] } }.orEmpty()
        val fresh = if (archived.isNotEmpty() && items.any { it.status != TodoItem.Status.COMPLETED }) {
            items.filterNot {
                it.status == TodoItem.Status.COMPLETED &&
                    it.content.trim().lowercase() in archived
            }
        } else items
        val capped = capActive(fresh.map { it.normalizedBlocked() })
        synchronized(lock) {
            _todos.value = capped
            _carriedOver.value = false
            _owner.value?.let { saveLocked(it, capped) }
        }
        return capped
    }

    companion object {
        /** Active list cap: enough for one request, never a history scroll. */
        const val MAX_ACTIVE_ITEMS = 12

        /** Prior-request archival: only parked items carry into a new request. */
        fun archiveForNewRequest(items: List<TodoItem>): List<TodoItem> =
            capActive(items.map { it.normalizedBlocked() }
                .filter { it.status.parked })

        /** Turn-end lifecycle: incomplete blocked gates downgrade. */
        fun downgradeIncompleteBlocked(items: List<TodoItem>): List<TodoItem> =
            items.map { it.normalizedBlocked() }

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
    }

    private fun loadLocked(sessionId: String): List<TodoItem> {
        cache[sessionId]?.let { return it }
        val file = directory?.let { file(it, sessionId) }
        val loaded = if (file != null && file.exists()) {
            runCatching { json.decodeFromString<List<TodoItem>>(file.readText()) }.getOrDefault(emptyList())
        } else emptyList()
        cache[sessionId] = loaded
        return loaded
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
