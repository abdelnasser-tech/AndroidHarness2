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
        assertEquals(listOf("Waiting on user", "Later"), store.todos.value.map { it.content })
        assertEquals(listOf(TodoItem.Status.DEFERRED, TodoItem.Status.DEFERRED),
            store.todos.value.map { it.status })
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
        assertEquals("Private task", store.todosFor("chat-a").single().content)
        assertEquals(TodoItem.Status.DEFERRED, store.todosFor("chat-a").single().status)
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
        assertEquals(items.drop(25).map { it.content }, stored.drop(9).map { it.content })
        assertEquals(items.drop(25).map { it.status }, stored.drop(9).map { it.status })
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
        assertEquals(listOf("Parked"), store.todos.value.map { it.content })
        assertEquals(TodoItem.Status.DEFERRED, store.todos.value.single().status)
        assertEquals(1, store.todos.value.single().completedWorkCount)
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

    @Test fun `carried blocked reasserted resets abandoned downgrades no duplicates`() {
        var clock = 1_000L
        val store = TodoStore(now = { clock })
        val gate = TodoItem("Gate", TodoItem.Status.BLOCKED,
            "waiting approval", "user", "approve")
        store.beginRun("chat-a")
        val stored = store.setAll(listOf(
            TodoItem("Done", TodoItem.Status.COMPLETED), gate,
            gate.copy(content = " gate  ")))
        assertEquals(2, stored.size)
        assertEquals(0, stored[1].blockedTurnsCarried)
        assertEquals(1, stored[1].completedWorkCount)
        assertEquals(1_000L, stored[1].updatedAt)

        clock = 2_000L
        store.beginRun("chat-a")
        assertEquals(TodoItem.Status.BLOCKED, store.todos.value.single().status)
        assertEquals(1, store.todos.value.single().blockedTurnsCarried)
        // Reassertion in the fresh list resets carry and stamps assertion time.
        val reasserted = store.setAll(listOf(gate))
        assertEquals(0, reasserted.single().blockedTurnsCarried)
        assertEquals(2_000L, reasserted.single().updatedAt)
        assertEquals(1, reasserted.single().completedWorkCount)
        store.endRun("chat-a")
        assertEquals(TodoItem.Status.BLOCKED, store.todos.value.single().status)

        clock = 3_000L
        store.beginRun("chat-a")
        assertEquals(1, store.todos.value.single().blockedTurnsCarried)
        // Abandoned for the fresh turn: turn end downgrades, no duplicate row.
        store.endRun("chat-a")
        assertEquals(1, store.todos.value.size)
        assertEquals(TodoItem.Status.DEFERRED, store.todos.value.single().status)
        assertEquals(0, store.todos.value.single().blockedTurnsCarried)
        assertEquals(3_000L, store.todos.value.single().updatedAt)
    }

    @Test fun `resumed and completed clear blocked carry and metadata`() {
        var clock = 10L
        val store = TodoStore(now = { clock })
        val gate = TodoItem("Gate", TodoItem.Status.BLOCKED,
            "waiting approval", "user", "approve")
        store.beginRun("chat-a")
        store.setAll(listOf(gate))
        store.beginRun("chat-a")
        assertEquals(1, store.todos.value.single().blockedTurnsCarried)
        clock = 20L
        val resumed = store.setAll(listOf(gate.copy(status = TodoItem.Status.IN_PROGRESS)))
        assertEquals(0, resumed.single().blockedTurnsCarried)
        assertEquals("", resumed.single().reason)
        assertEquals(20L, resumed.single().updatedAt)
        clock = 30L
        val completed = store.setAll(listOf(gate.copy(status = TodoItem.Status.COMPLETED)))
        assertEquals(0, completed.single().blockedTurnsCarried)
        assertEquals("", completed.single().owner)
        store.beginRun("chat-a")
        assertTrue(store.todos.value.isEmpty())
    }

    @Test fun `session scoped writes do not steal owner and new chat starts empty`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        store.setAll(listOf(TodoItem("A task", TodoItem.Status.IN_PROGRESS)), "chat-a")
        val other = store.setAll(listOf(
            TodoItem("B gate", TodoItem.Status.BLOCKED, "key", "user", "paste key")), "chat-b")
        assertEquals("chat-a", store.owner.value)
        assertEquals(listOf("A task"), store.todos.value.map { it.content })
        assertEquals(listOf("B gate"), other.map { it.content })
        assertEquals(listOf("B gate"), store.todosFor("chat-b").map { it.content })
        store.beginRun("chat-c")
        assertEquals("chat-c", store.owner.value)
        assertTrue(store.todos.value.isEmpty())
        assertFalse(store.carriedOver.value)
    }

    @Test fun `repeated identical write preserves compaction state`() {
        var clock = 100L
        val store = TodoStore(now = { clock })
        val gate = TodoItem("Gate", TodoItem.Status.BLOCKED,
            "waiting approval", "user", "approve")
        store.beginRun("chat-a")
        val first = store.setAll(listOf(
            TodoItem("Done", TodoItem.Status.COMPLETED), gate))
        clock = 200L
        // Compaction itself does not touch TodoStore; a repeated identical
        // assertion mid-turn must not clear, duplicate, or reset the row.
        val repeated = store.setAll(listOf(
            TodoItem("Done", TodoItem.Status.COMPLETED), gate, gate.copy(content = "GATE")))
        assertEquals(first, repeated)
        assertEquals(100L, repeated[1].updatedAt)
        assertEquals(1, repeated[1].completedWorkCount)
    }

    @Test fun `restart preserves complete blocked and downgrades incomplete legacy`() {
        val dir = tmp.newFolder("restart-todos")
        java.io.File(dir, "chat-a.json").writeText(
            """[{"content":"Old done","status":"COMPLETED"},""" +
            """{"content":"Open","status":"IN_PROGRESS"},""" +
            """{"content":"Gate","status":"BLOCKED","reason":"approval","owner":"user","nextAction":"approve"},""" +
            """{"content":"Vague","status":"BLOCKED"}]""")
        val reopened = TodoStore(dir)
        reopened.restore("chat-a")
        assertEquals(listOf("Gate", "Vague"), reopened.todos.value.map { it.content })
        assertEquals(listOf(TodoItem.Status.BLOCKED, TodoItem.Status.DEFERRED),
            reopened.todos.value.map { it.status })
        assertEquals(0, reopened.todos.value[0].blockedTurnsCarried)
        assertEquals(1, reopened.todos.value[0].completedWorkCount)
        // No resurrection of completed/open history on a second restore.
        val again = TodoStore(dir)
        again.restore("chat-a")
        assertEquals(listOf("Gate", "Vague"), again.todos.value.map { it.content })
    }

    @Test fun `completed work count survives parked archival`() {
        val store = TodoStore()
        store.beginRun("chat-a")
        val items = (1..29).map { TodoItem("Completed $it", TodoItem.Status.COMPLETED) } +
            (1..3).map { TodoItem("Gate $it", TodoItem.Status.BLOCKED,
                "waiting", "user", "approve $it") }
        val stored = store.setAll(items)
        assertEquals(TodoStore.MAX_ACTIVE_ITEMS, stored.size)
        assertEquals(29, stored.filter { it.status.parked }
            .maxOf { it.completedWorkCount })
        store.beginRun("chat-a")
        assertEquals(3, store.todos.value.size)
        assertTrue(store.todos.value.all { it.completedWorkCount == 29 })
        assertTrue(store.todos.value.all { it.blockedTurnsCarried == 1 })
    }
}
