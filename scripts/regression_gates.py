#!/usr/bin/env python3
"""Named regression gates over JUnit XML from the full unit-test run.

The full suite already ran; this only attributes it. A gate fails when
any named class executed zero tests, was skipped entirely, or failed,
so a deleted/renamed regression class cannot go silently green.
"""
import glob
import sys
import xml.etree.ElementTree as ET

P = "com.androidharness.app."
GATES = {
    "keyboard-ime": [P + "ui.chat.components.ComposerValueSyncTest",
                     P + "ui.chat.components.YandexPlainEditorTest"],
    "question-scale": [P + "ui.chat.QuestionCardVanillaTest",
                       P + "agent.AskUserOptionsTest"],
    "memory-search-empty": [P + "tools.MemoryToolsTest"],
    "cache-freeze": [P + "agent.FrozenSystemCacheTest",
                     P + "agent.ToolSchemaSnapshotTest",
                     P + "llm.CacheByteStabilityTest"],
    "cache-healthy": [P + "ui.chat.CacheUsageTest",
                      P + "llm.CacheReportingTest"],
    "notification-og-snooze": [P + "RunningNotificationTest",
                               P + "LiveUpdateShortTextTest",
                               P + "ui.settings.DiagnosticReportTest"],
    "exit-honesty": [P + "tools.ExitCodeExplanationTest"],
    "verification": [P + "agent.VerificationEvidenceTest"],
    "structured-errors-anti-thrash": [P + "agent.ToolFailurePolicyTest",
                                      P + "agent.LoopGuardTest"],
    "max-cache-compaction-keepalive": [P + "agent.HistoryCompactorTest",
                                       P + "agent.CacheKeepaliveTest"],
}


def main() -> int:
    files = sorted(glob.glob(
        "app/build/test-results/testDebugUnitTest/**/*.xml", recursive=True))
    if not files:
        print("GATE FAIL: no JUnit XML found")
        return 1
    stats = {}
    for path in files:
        root = ET.parse(path).getroot()
        name = root.get("name", "")
        stats[name] = (
            int(root.get("tests", 0)), int(root.get("failures", 0)),
            int(root.get("errors", 0)), int(root.get("skipped", 0)))
    failed = False
    for gate, classes in GATES.items():
        problems = []
        total = 0
        for cls in classes:
            tests, failures, errors, skipped = stats.get(cls, (0, 0, 0, 0))
            total += tests
            if tests == 0:
                problems.append(f"{cls} executed 0 tests (deleted/renamed?)")
            elif skipped >= tests:
                problems.append(f"{cls} all {tests} tests skipped")
            if failures or errors:
                problems.append(f"{cls} failures={failures} errors={errors}")
        if problems:
            failed = True
            print(f"Gate: {gate} FAIL")
            for problem in problems:
                print(f"  {problem}")
        else:
            print(f"Gate: {gate} PASS ({total} tests, {len(classes)} classes)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
