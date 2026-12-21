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
) {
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
 * cleared at run start. A list that is fully completed is dropped at the
 * next run start: a finished list never bleeds into a new prompt.
 */
class TodoStore(private val directory: File? = null) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val cache = mutableMapOf<String, List<TodoItem>>()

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
            val kept = if (saved.isNotEmpty() && saved.all { it.status == TodoItem.Status.COMPLETED }) {
                saveLocked(sessionId, emptyList())
                emptyList()
            } else saved
            _todos.value = kept
            _carriedOver.value = kept.isNotEmpty()
            _owner.value = sessionId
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
            _todos.value = loadLocked(sessionId)
            _carriedOver.value = false
            _owner.value = sessionId
        }
    }

    /** The saved list for [sessionId], without claiming the store. */
    fun todosFor(sessionId: String): List<TodoItem> = synchronized(lock) {
        if (_owner.value == sessionId) _todos.value else loadLocked(sessionId)
    }

    fun setAll(items: List<TodoItem>) {
        synchronized(lock) {
            _todos.value = items
            _carriedOver.value = false
            _owner.value?.let { saveLocked(it, items) }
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
