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
        for (gate in listOf("notification-shade", "question-vanilla-compact",
            "scroll-anchor-ime", "cache-false-problem", "queued-attachments",
            "shell-masked-failures", "memory-search-empty", "pil-preflight",
            "verifier-false-recheck", "keyboard-ime", "cache-freeze",
            "structured-errors-anti-thrash",
            "max-cache-compaction-keepalive", "keepalive-400", "locale-resources",
            "ffmpeg-preflight", "operit-borrowings", "capability-mode")) {
            assertTrue(gate, script.contains("\"$gate\""))
        }
        // Zero-executed named class fails, and so does deleting the one
        // pinned regression method while its class keeps running.
        assertTrue(script.contains("executed 0 tests"))
        assertTrue(script.contains("required regression method not executed"))
        // Max-cache gate carries the economics stress and proof-suite
        // classes (class-level; their schedule method names churn),
        // not just the compactor/keepalive classes.
        for (cls in listOf("agent.HistoryCompactorTest",
            "agent.CacheKeepaliveTest",
            "agent.CacheEconomicsStressTest",
            "agent.ProofSuiteTest", "data.SettingsRepositoryKeepaliveTest",
            "ui.settings.LocalizationResourcesTest",
            "llm.PromptCacheCompatibilityTest", "tools.LogcatToolTest")) {
            assertTrue(cls, script.contains(cls))
        }
        for (method in listOf(
            "builder is BigText only with zero progress extras",
            "channels exist before forced post in onCreate and onStartCommand forces",
            "card shell and header stay vanilla",
            "exact upstream render and no summary or redesign",
            "tool card expansion while pinned is followed however large",
            "long message reading is never snapped back to question top",
            "healthy append history at high hit is not a problem",
            "healthy append stays compact at any percent, problem is event based",
            "queued steer display keeps attached image names",
            "maskedChainFailureWithExitZeroIsNamed",
            "ghBadInterpreterChainExitMaskingExactRegression",
            "echoed verified fraction and masked checks do not pass",
            "memory_search empty result is success not error",
            "pilMissingPreflightFallbackExactRegression",
            "image read preflight converts or blocks",
            "cleanup verified 33 of 33 clears false recheck exact regression",
            "unknown keeps recheck and lint does not erase failed test",
            "chain recheck recovers and read only shell does not stale",
            "keepalive 400 cold return exact fixture names cause pending and stop",
            "keepalive stop reason token is not truncated at 48 chars",
            "long stop reason and pending names survive verbatim, secret drops",
            "repeated folds shrink and the folded prefix is byte stable",
            "compactionThresholdProofPin",
            "shade visibility check is read only and app never snoozes 9101",
            "notificationSnoozeClassifierAndProvenance",
            "exact schema bytes survive restart despite live schema changes",
            "new tools join the deferred index and never append to the attached list",
            "retranslationDebtStringsAreTranslatedInEveryLocale",
            "keepaliveProbeStringsAreCurrentInEveryLocale",
            "androidLanguageListDeclaresAllSupportedLanguages",
            "dense interval is fixed 15 through the dense phase then ladders",
            "first eviction repopulates and protects second eviction stops",
            "pre-fire gate skips likely cold and unaffordable pings",
            "budget fractions tranche by idle and overnight is proven only",
            "storedLegacy25ReadsAs15UntilExplicitWrite",
            "sparse30_45_60AreKeptExact",
            "silentTrailingEchoTrueColonExitZeroMaskUnknownStage",
            "ffmpegMissingPreflightGuidance",
            "unicodeDecodeErrorsReplaceGuidance",
            "large requests report the cap and invalid levels never become verbose",
            "read only chain failure later generic passes no recheck and producer rerun clears masked",
            "per stage check position mutation after and trailing and echo",
            "masked fraction inline echo and mutation after never pass",
            "peek pin reads without writing and empty pin is valid",
            "no retention stays dense and never earns overnight budget",
            "named cache field rejection strips exactly that field level",
            "video note demands ffmpeg preflight and no unseen content claims",
            "hiddenReasoningOnlyGetsAnswerNudge",
            "colonPackageAndLoadableSuggestionsAreExact",
            "checks carry short evidence ids")) {
            assertTrue(method, script.contains(method))
        }
        for (workflow in listOf(".github/workflows/androidharness2-build.yml",
            ".github/workflows/pr-build.yml", ".github/workflows/nightly.yml")) {
            assertTrue(workflow,
                read(workflow).contains("python3 scripts/regression_gates.py"))
        }
        // A gate-script-only change must still trigger the workflows
        // that run it, or a broken gate merges untested.
        for (workflow in listOf(".github/workflows/pr-build.yml",
            ".github/workflows/nightly.yml")) {
            assertTrue(workflow,
                read(workflow).contains("- \"scripts/regression_gates.py\""))
        }
    }

    @Test fun everyNamedGateClassExistsInTestSources() {
        val script = read("scripts/regression_gates.py")
        val named = Regex("P \\+ \"([^\"]+)\"").findAll(script)
            .map { "com.androidharness.app." + it.groupValues[1] }
            .toSet()
        assertTrue("no gate classes parsed", named.isNotEmpty())
        for (fqcn in named) {
            val dir = fqcn.substringBeforeLast('.').replace('.', '/')
            val simple = fqcn.substringAfterLast('.')
            val roots = listOf(File("src/test/java/$dir"),
                File("app/src/test/java/$dir"),
                File("../app/src/test/java/$dir"))
            val declared = roots.filter { it.isDirectory }
                .flatMap { it.listFiles()?.toList() ?: emptyList() }
                .filter { it.name.endsWith(".kt") }
                .any { it.readText().contains("class $simple") }
            assertTrue("$fqcn not declared under $dir", declared)
        }
    }
}
