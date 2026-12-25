package com.androidharness.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Named regression gates cannot drift out of CI silently. */
class RegressionGatesTest {
    private fun read(path: String): String =
        listOf(File(path), File("app/$path"), File("../$path"))
            .firstOrNull { it.exists() }?.readText() ?: error("missing $path")

    @Test fun gatesAreNamedAndWired() {
        val script = read("scripts/regression_gates.py")
        for (gate in listOf("keyboard-ime", "question-scale", "memory-search-empty",
            "cache-freeze", "cache-healthy", "notification-og-snooze", "exit-honesty",
            "verification", "structured-errors-anti-thrash",
            "max-cache-compaction-keepalive")) {
            assertTrue(gate, script.contains("\"$gate\""))
        }
        assertTrue(script.contains("executed 0 tests"))
        for (workflow in listOf(".github/workflows/androidharness2-build.yml",
            ".github/workflows/pr-build.yml", ".github/workflows/nightly.yml")) {
            assertTrue(workflow, read(workflow).contains("python3 scripts/regression_gates.py"))
        }
    }
}
