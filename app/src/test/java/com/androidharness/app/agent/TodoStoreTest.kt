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

    @Test fun `only blocked and deferred items carry into the next run`() {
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
        assertEquals(items.drop(2).map { it.normalizedBlocked() }, store.todos.value)
        assertTrue(store.carriedOver.value)
        store.setAll(items.drop(2).map { it.normalizedBlocked() })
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
            listOf(TodoItem("Private task", TodoItem.Status.DEFERRED)),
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
            listOf(TodoItem.Status.DEFERRED),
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

    @Test fun `28 item device list archives at new request and caps within a turn`() {
        val items = (1..25).map { TodoItem("Completed $it", TodoItem.Status.COMPLETED) } + listOf(
            TodoItem("Verify mode toggling and note rendering after the fix", TodoItem.Status.IN_PROGRESS),
            TodoItem("Build guard v4"),
            TodoItem("Verify v4"),
        )
        assertEquals(28, items.size)
        val store = TodoStore()
        store.beginRun("chat-a")
        val stored = store.setAll(items)
        assertEquals(TodoStore.MAX_ACTIVE_ITEMS, stored.size)
        assertEquals(9, stored.count { it.status == TodoItem.Status.COMPLETED })
        assertEquals("Completed 17", stored.first().content)
        assertEquals("Completed 25", stored[8].content)
        assertEquals(items.drop(25), stored.drop(9))
        store.beginRun("chat-a")
        assertTrue(store.todos.value.isEmpty())
        assertFalse(store.carriedOver.value)
    }

    @Test fun `restore archives prior completed and open items keeping parked`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(
            TodoItem("Done", TodoItem.Status.COMPLETED),
            TodoItem("Open", TodoItem.Status.IN_PROGRESS),
            TodoItem("Parked", TodoItem.Status.DEFERRED),
        ))
        val fresh = TodoStore()
        fresh.restore("chat-a")
        assertTrue(fresh.todos.value.isEmpty())
        store.restore("chat-a")
        assertEquals(listOf(TodoItem("Parked", TodoItem.Status.DEFERRED)), store.todos.value)
    }

    @Test fun `restated archived completed items drop from fresh list`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(
            TodoItem("Old done", TodoItem.Status.COMPLETED),
            TodoItem("Old open", TodoItem.Status.IN_PROGRESS),
        ))
        store.beginRun("chat-a")
        val stored = store.setAll(listOf(
            TodoItem("Old done", TodoItem.Status.COMPLETED),
            TodoItem("New work", TodoItem.Status.IN_PROGRESS),
        ))
        assertEquals(listOf("New work"), stored.map { it.content })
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

    @Test fun `blocked lifecycle requires reason owner next and downgrades`() {
        val store = TodoStore(); store.beginRun("chat-a")
        val complete = TodoItem("Gate", TodoItem.Status.BLOCKED,
            "waiting approval", "user", "approve")
        val incomplete = TodoItem("Vague", TodoItem.Status.BLOCKED)
        val stored = store.setAll(listOf(complete, incomplete,
            TodoItem("Done", TodoItem.Status.COMPLETED)))
        assertEquals(TodoItem.Status.BLOCKED, stored[0].status)
        assertEquals(TodoItem.Status.DEFERRED, stored[1].status)
        store.endRun("chat-a")
        store.beginRun("chat-a")
        assertEquals(listOf("Gate", "Vague"), store.todos.value.map { it.content })
        // Resumed/completed/abandoned: fresh list replaces, no stacking.
        store.setAll(listOf(complete.copy(status = TodoItem.Status.COMPLETED)))
        store.beginRun("chat-a")
        assertTrue(store.todos.value.isEmpty())
        store.beginRun("chat-b")
        assertTrue(store.todos.value.isEmpty())
    }
}
