package com.androidharness.app.data

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionRetainedIdTest {
    private fun message(id: String?, createdAt: Long, text: String = id ?: "synthetic") =
        ChatMessage(role = Role.USER, text = text, id = id, createdAt = createdAt)

    @Test
    fun `retained boundary is the first persisted message of the tail`() {
        val history = listOf(
            message(null, 0, "summary"),
            message("a", 100), message("b", 100), message("c", 100), message("d", 200),
        )
        assertEquals("c", retainedBoundaryMessage(history, 2)?.id)
        assertEquals("a", retainedBoundaryMessage(history, 99)?.id)
        assertNull(retainedBoundaryMessage(history, 0))
        assertNull(retainedBoundaryMessage(emptyList(), 3))
    }

    @Test
    fun `id slice excludes summarized rows sharing the boundary millisecond`() {
        // b and c share the retained boundary timestamp. The legacy
        // timestamp slice would resurrect b after the summary; the
        // frozen id slice keeps exactly the retained tail.
        val history = listOf(
            message("a", 100), message("b", 100), message("c", 100), message("d", 200),
        )
        assertEquals(listOf("c", "d"), sliceRetained(history, "c", since = 100).map { it.id })
        assertEquals(listOf("b", "c", "d"), sliceRetained(history, null, since = 100).map { it.id })
    }

    @Test
    fun `missing retained id falls back to the timestamp slice`() {
        val history = listOf(message("a", 100), message("b", 200), message("c", 300))
        assertEquals(listOf("b", "c"), sliceRetained(history, "gone", since = 200).map { it.id })
        assertEquals(listOf("a", "b", "c"), sliceRetained(history, "gone", since = 0).map { it.id })
        assertEquals(listOf("a", "b", "c"), sliceRetained(history, null, since = 0).map { it.id })
    }

    @Test
    fun `migration 30 to 31 is additive only`() {
        val statements = mutableListOf<String>()
        val db = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(androidx.sqlite.db.SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL") statements += args[0] as String
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as androidx.sqlite.db.SupportSQLiteDatabase
        val migration = com.androidharness.app.data.db.AppDatabase.MIGRATION_30_31
        assertEquals(30, migration.startVersion)
        assertEquals(31, migration.endVersion)
        migration.migrate(db)
        assertEquals(
            listOf("ALTER TABLE sessions ADD COLUMN compactionRetainedId TEXT"),
            statements,
        )
        assertTrue(statements.none {
            it.contains("DROP") || it.contains("DELETE") || it.contains("UPDATE")
        })
    }
}
