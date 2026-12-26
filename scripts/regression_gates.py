#!/usr/bin/env python3
"""Named regression gates over JUnit XML from the full unit-test run.

The full suite already ran; this only attributes it. A gate fails when
any named class executed zero tests, was skipped entirely, or failed,
so a deleted/renamed regression class cannot go silently green. Gates
also pin individual regression methods: deleting the one method that
covers a shipped bug fails the gate even while its class still runs
hundreds of other tests. A pinned method must appear as an executed
(not skipped, not failed) testcase in the XML.

Usage: regression_gates.py [results-dir]
  results-dir defaults to app/build/test-results/testDebugUnitTest.
  The argument exists so the gate logic itself can be proven locally
  against synthetic JUnit XML; CI runs it with no argument.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

P = "com.androidharness.app."

# gate -> (classes, [(class, required executed testcase name), ...])
# Testcase names are JUnit method names verbatim: Kotlin backtick names
# keep their spaces, camelCase names stay camelCase. Matching is by
# substring so parameterized suffixes ("name [1]") still count.
GATES = {
    "notification-shade": (
        [P + "RunningNotificationTest",
         P + "LiveUpdateShortTextTest",
         P + "ui.settings.DiagnosticReportTest"],
        [(P + "RunningNotificationTest",
          "builder is BigText only with zero progress extras"),
         (P + "RunningNotificationTest",
          "channels exist before forced post in onCreate and onStartCommand forces"),
         (P + "RunningNotificationTest",
          "shade visibility check is read only and app never snoozes 9101"),
         (P + "ui.settings.DiagnosticReportTest",
          "notificationSnoozeClassifierAndProvenance")],
    ),
    "question-vanilla-compact": (
        [P + "ui.chat.QuestionCardVanillaTest",
         P + "agent.AskUserOptionsTest"],
        [(P + "ui.chat.QuestionCardVanillaTest",
          "card shell and header stay vanilla"),
         (P + "ui.chat.QuestionCardVanillaTest",
          "exact upstream render and no summary or redesign")],
    ),
    "scroll-anchor-ime": (
        [P + "ui.chat.ChatFollowPinTest",
         P + "ui.chat.ChatDetailScrollTest",
         P + "ui.chat.UserScrollObserverTest",
         P + "ui.chat.components.ComposerValueSyncTest"],
        # Contains the keyboard-shrinks-viewport pin: the pin must stay
        # on the bottom when the IME resizes the list.
        [(P + "ui.chat.ChatFollowPinTest",
          "tool card expansion while pinned is followed however large"),
         (P + "ui.chat.ChatFollowPinTest",
          "long message reading is never snapped back to question top")],
    ),
    "cache-false-problem": (
        [P + "ui.chat.CacheUsageTest",
         P + "llm.CacheReportingTest"],
        [(P + "ui.chat.CacheUsageTest",
          "healthy append history at high hit is not a problem"),
         (P + "ui.chat.CacheUsageTest",
          "healthy append stays compact at any percent, problem is event based")],
    ),
    "queued-attachments": (
        [P + "ui.chat.MessageQueueCardTest",
         P + "ui.chat.AttachmentReadinessTest",
         P + "ui.chat.FileAttachmentsTest"],
        [(P + "ui.chat.MessageQueueCardTest",
          "queued steer display keeps attached image names")],
    ),
    "shell-masked-failures": (
        [P + "tools.ExitCodeExplanationTest",
         P + "tools.LogcatToolTest",
         P + "agent.VerificationEvidenceTest"],
        [(P + "tools.ExitCodeExplanationTest",
          "maskedChainFailureWithExitZeroIsNamed"),
         (P + "tools.ExitCodeExplanationTest",
          "unicodeDecodeErrorsReplaceGuidance"),
         (P + "tools.LogcatToolTest",
          "large requests report the cap and invalid levels never become verbose"),
         (P + "agent.VerificationEvidenceTest",
          "read only chain failure later generic passes no recheck and producer rerun clears masked"),
         (P + "tools.ExitCodeExplanationTest",
          "ghBadInterpreterChainExitMaskingExactRegression"),
         (P + "agent.VerificationEvidenceTest",
          "echoed verified fraction and masked checks do not pass"),
         (P + "tools.ExitCodeExplanationTest",
          "silentTrailingEchoTrueColonExitZeroMaskUnknownStage"),
         (P + "tools.ExitCodeExplanationTest",
          "ffmpegMissingPreflightGuidance"),
         (P + "agent.VerificationEvidenceTest",
          "per stage check position mutation after and trailing and echo"),
         (P + "agent.VerificationEvidenceTest",
          "masked fraction inline echo and mutation after never pass")],
    ),
    "memory-search-empty": (
        [P + "tools.MemoryToolsTest"],
        [(P + "tools.MemoryToolsTest",
          "memory_search empty result is success not error")],
    ),
    "pil-preflight": (
        [P + "tools.ExitCodeExplanationTest",
         P + "agent.SelfAwarenessGuardTest"],
        [(P + "tools.ExitCodeExplanationTest",
          "pilMissingPreflightFallbackExactRegression"),
         (P + "agent.SelfAwarenessGuardTest",
          "image read preflight converts or blocks")],
    ),
    "ffmpeg-preflight": (
        [P + "tools.ExitCodeExplanationTest",
         P + "ui.chat.FileAttachmentsTest"],
        [(P + "tools.ExitCodeExplanationTest",
          "ffmpegMissingPreflightGuidance"),
         (P + "ui.chat.FileAttachmentsTest",
          "video note demands ffmpeg preflight and no unseen content claims")],
    ),
    "verifier-false-recheck": (
        [P + "agent.VerificationEvidenceTest"],
        [(P + "agent.VerificationEvidenceTest",
          "cleanup verified 33 of 33 clears false recheck exact regression"),
         (P + "agent.VerificationEvidenceTest",
          "unknown keeps recheck and lint does not erase failed test"),
         (P + "agent.VerificationEvidenceTest",
          "chain recheck recovers and read only shell does not stale")],
    ),
    "keyboard-ime": (
        [P + "ui.chat.components.ComposerValueSyncTest",
         P + "ui.chat.components.YandexPlainEditorTest"],
        [],
    ),
    "cache-freeze": (
        [P + "agent.FrozenSystemCacheTest",
         P + "agent.ToolSchemaSnapshotTest",
         P + "llm.CacheByteStabilityTest"],
        [(P + "agent.ToolSchemaSnapshotTest",
          "exact schema bytes survive restart despite live schema changes"),
         (P + "agent.ToolSchemaSnapshotTest",
          "new tools join the deferred index and never append to the attached list"),
         (P + "agent.FrozenSystemCacheTest",
          "peek pin reads without writing and empty pin is valid")],
    ),
    "locale-resources": (
        [P + "ui.settings.LocalizationResourcesTest"],
        [(P + "ui.settings.LocalizationResourcesTest",
          "retranslationDebtStringsAreTranslatedInEveryLocale"),
         (P + "ui.settings.LocalizationResourcesTest",
          "keepaliveProbeStringsAreCurrentInEveryLocale"),
         (P + "ui.settings.LocalizationResourcesTest",
          "androidLanguageListDeclaresAllSupportedLanguages")],
    ),
    "structured-errors-anti-thrash": (
        [P + "agent.ToolFailurePolicyTest",
         P + "agent.LoopGuardTest"],
        [],
    ),
    # CacheEconomicsStressTest and ProofSuiteTest join at class level:
    # their keepalive-schedule method names churn with the schedule
    # itself, so pinning those would be brittle; the zero-executed
    # class check still fails if either class is deleted, renamed, or
    # skipped wholesale. Only schedule-independent compaction names
    # are pinned.
    "max-cache-compaction-keepalive": (
        [P + "agent.HistoryCompactorTest",
         P + "agent.CacheKeepaliveTest",
         P + "agent.CacheEconomicsStressTest",
         P + "agent.ProofSuiteTest",
         P + "data.SettingsRepositoryKeepaliveTest"],
        [(P + "agent.CacheEconomicsStressTest",
          "repeated folds shrink and the folded prefix is byte stable"),
         (P + "agent.ProofSuiteTest",
          "compactionThresholdProofPin"),
         (P + "agent.CacheKeepaliveTest",
          "dense interval is fixed 15 through the dense phase then ladders"),
         (P + "agent.CacheKeepaliveTest",
          "first eviction repopulates and protects second eviction stops"),
         (P + "agent.CacheKeepaliveTest",
          "pre-fire gate skips likely cold and unaffordable pings"),
         (P + "agent.CacheKeepaliveTest",
          "budget fractions tranche by idle and overnight is proven only"),
         (P + "data.SettingsRepositoryKeepaliveTest",
          "storedLegacy25ReadsAs15UntilExplicitWrite"),
         (P + "data.SettingsRepositoryKeepaliveTest",
          "sparse30_45_60AreKeptExact"),
         (P + "agent.CacheKeepaliveTest",
          "no retention stays dense and never earns overnight budget")],
    ),
    # Cold return after keepalive ping HTTP 400 not retried: the
    # exact 72.4 percent fixture, pending count equals listed
    # names, and the stop reason survives untruncated.
    "keepalive-400": (
        [P + "ui.chat.CacheUsageTest",
         P + "agent.CacheKeepaliveTest",
         P + "llm.CacheDiagnosticsTest",
         P + "llm.PromptCacheCompatibilityTest"],
        [(P + "ui.chat.CacheUsageTest",
          "keepalive 400 cold return exact fixture names cause pending and stop"),
         (P + "agent.CacheKeepaliveTest",
          "keepalive stop reason token is not truncated at 48 chars"),
         (P + "llm.CacheDiagnosticsTest",
          "long stop reason and pending names survive verbatim, secret drops"),
         (P + "llm.PromptCacheCompatibilityTest",
          "named cache field rejection strips exactly that field level")],
    ),
    "operit-borrowings": (
        [P + "agent.FinalGuardsEventSequenceTest",
         P + "tools.ToolNameAliasesTest",
         P + "agent.VerificationEvidenceTest",
         P + "local.LocalChatCodecTest"],
        [(P + "agent.FinalGuardsEventSequenceTest", "hiddenReasoningOnlyGetsAnswerNudge"),
         (P + "tools.ToolNameAliasesTest", "colonPackageAndLoadableSuggestionsAreExact"),
         (P + "agent.VerificationEvidenceTest", "checks carry short evidence ids"),
         (P + "local.LocalChatCodecTest", "unknown tools pass through for self correction")],
    ),
    # Operit2 capability tiers: execution gating only, frozen schemas.
    "capability-mode": (
        [P + "agent.CapabilityGateTest"],
        [(P + "agent.CapabilityGateTest", "capabilityTiersBlockWritesAtExecutionOnly"),
         (P + "agent.CapabilityGateTest", "planModeIsReadOnlyTierRegardlessOfCapability")],
    ),
}


def _int_attr(elem, name):
    return int(elem.get(name, 0))


def parse_results(files):
    """Return (stats, problems).

    stats maps class name to a dict with tests/failures/errors/skipped
    counts plus the set of executed testcase names. Counts are summed
    across files (a class split over reruns or shards must not be
    overwritten by the last file seen). When testcase elements are
    present they are authoritative over the suite attributes, so a
    suite claiming tests=N with every testcase skipped still fails.
    Malformed XML is a gate failure naming the file, not a traceback.
    """
    stats = {}
    problems = []
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as exc:
            problems.append(f"{path}: malformed JUnit XML ({exc})")
            continue
        suites = [root] if root.tag == "testsuite" else \
            list(root.iter("testsuite"))
        if not suites:
            problems.append(f"{path}: no testsuite element")
            continue
        for suite in suites:
            name = suite.get("name", "")
            if not name:
                problems.append(f"{path}: testsuite without a name")
                continue
            cases = suite.findall("testcase")
            executed = set()
            if cases:
                tests = len(cases)
                failures = sum(1 for c in cases
                               if c.find("failure") is not None)
                errors = sum(1 for c in cases
                             if c.find("error") is not None)
                skipped = sum(1 for c in cases
                              if c.find("skipped") is not None)
                for case in cases:
                    if case.find("skipped") is None and \
                            case.find("failure") is None and \
                            case.find("error") is None:
                        executed.add(case.get("name", ""))
            else:
                try:
                    tests = _int_attr(suite, "tests")
                    failures = _int_attr(suite, "failures")
                    errors = _int_attr(suite, "errors")
                    skipped = _int_attr(suite, "skipped")
                except ValueError:
                    problems.append(
                        f"{path}: non-integer counts for {name}")
                    continue
            entry = stats.setdefault(name, {
                "tests": 0, "failures": 0, "errors": 0,
                "skipped": 0, "executed": set()})
            entry["tests"] += tests
            entry["failures"] += failures
            entry["errors"] += errors
            entry["skipped"] += skipped
            entry["executed"] |= executed
    return stats, problems


def main(argv) -> int:
    if len(argv) > 2:
        print("usage: regression_gates.py [results-dir]")
        return 2
    results_dir = argv[1] if len(argv) == 2 else \
        "app/build/test-results/testDebugUnitTest"
    files = sorted(glob.glob(os.path.join(results_dir, "**", "*.xml"),
                             recursive=True))
    if not files:
        print(f"GATE FAIL: no JUnit XML found under {results_dir}")
        return 1
    stats, problems = parse_results(files)
    failed = bool(problems)
    for problem in problems:
        print(f"GATE FAIL: {problem}")
    for gate, (classes, required) in GATES.items():
        gate_problems = []
        total = 0
        if not classes:
            gate_problems.append("gate names no classes (vacuous gate)")
        for cls in classes:
            entry = stats.get(cls)
            if entry is None or entry["tests"] - entry["skipped"] <= 0:
                seen = 0 if entry is None else entry["tests"]
                gate_problems.append(
                    f"{cls} executed 0 tests "
                    f"(tests={seen}, deleted/renamed/all skipped?)")
                continue
            total += entry["tests"] - entry["skipped"]
            if entry["failures"] or entry["errors"]:
                gate_problems.append(
                    f"{cls} failures={entry['failures']} "
                    f"errors={entry['errors']}")
        for cls, method in required:
            entry = stats.get(cls)
            executed = entry["executed"] if entry else set()
            if not any(method in name for name in executed):
                gate_problems.append(
                    f"{cls} required regression method not executed: "
                    f"{method!r} (deleted/renamed/skipped/failed?)")
        if gate_problems:
            failed = True
            print(f"Gate: {gate} FAIL")
            for problem in gate_problems:
                print(f"  {problem}")
        else:
            print(f"Gate: {gate} PASS "
                  f"({total} executed tests, {len(classes)} classes, "
                  f"{len(required)} pinned methods)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
