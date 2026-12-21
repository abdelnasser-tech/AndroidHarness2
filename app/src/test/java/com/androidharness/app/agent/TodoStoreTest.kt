package com.androidharness.app.agent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TodoStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `a fully completed list does not bleed into the next run`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(TodoItem("Previous work", TodoItem.Status.COMPLETED)))
        store.beginRun("chat-a")
        assertEquals("chat-a", store.owner.value)
        assertTrue(store.todos.value.isEmpty())
        assertFalse(store.carriedOver.value)
    }

    @Test fun `open blocked and deferred items carry into the next run`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        val items = listOf(
            TodoItem("Done part", TodoItem.Status.COMPLETED),
            TodoItem("Still open", TodoItem.Status.IN_PROGRESS),
            TodoItem("Waiting on user", TodoItem.Status.BLOCKED),
            TodoItem("Later", TodoItem.Status.DEFERRED),
        )
        store.setAll(items)
        assertFalse(store.carriedOver.value)
        store.beginRun("chat-a")
        assertEquals(items, store.todos.value)
        assertTrue(store.carriedOver.value)
        store.setAll(items.drop(1))
        assertFalse(store.carriedOver.value)
    }

    @Test fun `switching chats hides but keeps the other session list`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(TodoItem("Private task", TodoItem.Status.BLOCKED)))
        store.beginRun("chat-b")
        assertEquals("chat-b", store.owner.value)
        assertTrue(store.todos.value.isEmpty())
        assertEquals(
            listOf(TodoItem("Private task", TodoItem.Status.BLOCKED)),
            store.todosFor("chat-a"),
        )
        store.beginRun("chat-a")
        assertEquals("Private task", store.todos.value.single().content)
        assertTrue(store.carriedOver.value)
    }

    @Test fun `lists persist per session on disk across store instances`() {
        val dir = tmp.newFolder("todos")
        val first = TodoStore(dir)
        first.beginRun("chat-a")
        first.setAll(listOf(
            TodoItem("Ship it", TodoItem.Status.COMPLETED),
            TodoItem("Needs a key", TodoItem.Status.BLOCKED),
        ))
        first.beginRun("chat-b")
        first.setAll(listOf(TodoItem("Other chat", TodoItem.Status.DEFERRED)))

        val reopened = TodoStore(dir)
        reopened.beginRun("chat-a")
        assertEquals(
            listOf(TodoItem.Status.COMPLETED, TodoItem.Status.BLOCKED),
            reopened.todos.value.map { it.status },
        )
        assertTrue(reopened.carriedOver.value)
        assertEquals("Other chat", reopened.todosFor("chat-b").single().content)
    }

    @Test fun `restore shows a saved list but never steals a running session`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(TodoItem("Parked", TodoItem.Status.DEFERRED)))
        store.beginRun("chat-b")
        store.restore("chat-a")
        assertEquals("chat-b", store.owner.value)
        assertTrue(store.todos.value.isEmpty())

        val fresh = TodoStore()
        fresh.restore("chat-a")
        assertEquals("chat-a", fresh.owner.value)
    }

    @Test fun `open and parked classification`() {
        assertTrue(TodoItem.Status.PENDING.open)
        assertTrue(TodoItem.Status.IN_PROGRESS.open)
        assertFalse(TodoItem.Status.COMPLETED.open)
        assertFalse(TodoItem.Status.BLOCKED.open)
        assertFalse(TodoItem.Status.DEFERRED.open)
        assertTrue(TodoItem.Status.BLOCKED.parked)
        assertTrue(TodoItem.Status.DEFERRED.parked)
        assertFalse(TodoItem.Status.PENDING.parked)
    }
}
