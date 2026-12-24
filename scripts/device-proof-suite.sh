#!/system/bin/sh
# AndroidHarness2 device proof suite — read-only checks C1-C8 (handoff
# device checks) plus pointers for the Gemini model-turn checks G1-G5.
#
# Read-only by construction: no writes, no settings changes, no model
# requests. Cost per run: $0 and a few seconds of shell. Run it from
# the app's shell tool (root tier sees more; unprivileged runs report
# UNKNOWN where Android denies a path instead of guessing).
#
# Verdicts: PASS = evidence read and matches expectation.
#           FAIL = evidence read and contradicts expectation.
#           UNKNOWN = evidence unreadable here (permission, missing
#                     tool/path); never counted as pass or fail.
# Exit code: 0 when nothing FAILs, 1 otherwise.
#
# Path overrides exist only so the script can be simulation-tested
# off-device; on the phone the defaults are the real paths.

LAST_KMSG="${AH2_PROOF_LAST_KMSG:-/proc/last_kmsg}"
ANR_DIR="${AH2_PROOF_ANR_DIR:-/data/anr}"
LOG_DIR="${AH2_PROOF_LOG_DIR:-/data/log}"
MODULE_PROP="${AH2_PROOF_MODULE_PROP:-/data/adb/modules/zygisk_vector/module.prop}"
BACKUP_DIR="${AH2_PROOF_BACKUP_DIR:-/sdcard/Download/AndroidHarness2/backups}"

fails=0
report() { # id verdict evidence...
    id="$1"; verdict="$2"; shift 2
    [ "$verdict" = "FAIL" ] && fails=$((fails + 1))
    printf '%s %s %s\n' "$id" "$verdict" "$*"
}
# First line of a command's output, bounded; empty when unavailable.
first_line() { "$@" 2>/dev/null | head -n 1 | cut -c 1-160; }

echo "AndroidHarness2 device proof suite (read-only, \$0, no model requests)"

# C1 boot and panic archaeology: uptime + boot reasons readable;
# previous-boot panic presence is evidence, not a failure by itself.
up="$(first_line uptime)"
reason="$(first_line getprop sys.boot.reason)"
reason_last="$(first_line getprop sys.boot.reason.last)"
if [ -n "$up" ] || [ -n "$reason" ]; then
    panic="last_kmsg unreadable"
    if [ -r "$LAST_KMSG" ]; then
        n="$(grep -a -c 'page allocation failure' "$LAST_KMSG" 2>/dev/null)"
        if grep -a -q -m1 'Kernel panic' "$LAST_KMSG" 2>/dev/null; then
            panic="previous-boot Kernel panic present, page-allocation failures=${n:-?}"
        else
            panic="no Kernel panic in last_kmsg, page-allocation failures=${n:-?}"
        fi
    fi
    report C1 PASS "uptime=[$up] boot.reason=[$reason] boot.reason.last=[$reason_last] $panic"
else
    report C1 UNKNOWN "uptime/getprop unavailable in this shell"
fi

# C2 newest ANR subject: readable newest trace, or provably none.
if [ -d "$ANR_DIR" ]; then
    newest="$(ls -t "$ANR_DIR"/anr_2* 2>/dev/null | head -n 1)"
    if [ -z "$newest" ]; then
        report C2 PASS "no ANR traces in $ANR_DIR"
    elif [ -r "$newest" ]; then
        subject="$(head -n 3 "$newest" 2>/dev/null | tr '\n' ' ' | cut -c 1-160)"
        report C2 PASS "newest=$newest [$subject]"
    else
        report C2 UNKNOWN "newest ANR $newest exists but is unreadable here"
    fi
else
    report C2 UNKNOWN "$ANR_DIR not visible in this shell (needs privilege)"
fi

# C3 artd state: the Dec 22 freeze chain ran through artd; it must
# be registered and running. Explicit absence is the one hard FAIL.
svc="$(first_line service check artd)"
state="$(first_line getprop init.svc.artd)"
proc="$(first_line pgrep -fa 'bin/artd')"
if [ -n "$proc" ] || [ "$state" = "running" ]; then
    report C3 PASS "init.svc.artd=[$state] service=[$svc] proc=[$proc]"
elif [ -n "$svc" ] || [ -n "$state" ]; then
    report C3 FAIL "artd not running: init.svc.artd=[$state] service=[$svc]"
else
    report C3 UNKNOWN "service/getprop unavailable in this shell"
fi

# C4 own daemon CPU: keeper processes visible with CPU, or provably
# none running. Either is evidence; invisibility is UNKNOWN.
if command -v top >/dev/null 2>&1; then
    keepers="$(top -b -n1 -m 20 2>/dev/null | grep -E 'rotation_guard|artd_keeper|keeper|logcat' | head -n 5 | tr '\n' ';' | cut -c 1-240)"
    if [ -n "$keepers" ]; then
        report C4 PASS "keeper rows: $keepers"
    else
        report C4 PASS "no keeper/logcat rows in top 20 (none running or idle below cutoff)"
    fi
else
    report C4 UNKNOWN "top unavailable in this shell"
fi

# C5 panic history list: count dumpstate lastkmsg panic archives.
if [ -d "$LOG_DIR" ]; then
    count=0; latest=""
    for f in "$LOG_DIR"/dumpstate_lastkmsg_*_KP.log.gz; do
        [ -e "$f" ] || continue
        count=$((count + 1)); latest="$f"
    done
    report C5 PASS "panic archives=$count latest=[$latest]"
else
    report C5 UNKNOWN "$LOG_DIR not visible in this shell (needs privilege)"
fi

# C6 jobscheduler dexopt registration: present is PASS; absent is
# UNKNOWN, not FAIL — the job is not registered on every build/state.
if command -v dumpsys >/dev/null 2>&1; then
    dex="$(dumpsys jobscheduler 2>/dev/null | grep -i -m1 -A3 dexopt | tr '\n' ' ' | cut -c 1-200)"
    if [ -n "$dex" ]; then
        report C6 PASS "dexopt job: $dex"
    else
        report C6 UNKNOWN "no dexopt job in dumpsys jobscheduler output (absent or permission-limited)"
    fi
else
    report C6 UNKNOWN "dumpsys unavailable in this shell"
fi

# C7 module identity without pm path: version from module.prop only;
# never invent a version when the file is absent (guard G/T6).
if [ -r "$MODULE_PROP" ]; then
    ver="$(grep -m1 '^version=' "$MODULE_PROP" 2>/dev/null | cut -c 1-80)"
    if [ -n "$ver" ]; then
        report C7 PASS "$MODULE_PROP $ver"
    else
        report C7 FAIL "$MODULE_PROP readable but has no version= line"
    fi
else
    report C7 UNKNOWN "$MODULE_PROP absent/unreadable (module not installed or needs privilege); version not guessed"
fi

# C8 sanity listing: backup directory exists and is listable.
if [ -d "$BACKUP_DIR" ]; then
    listing="$(ls -lt "$BACKUP_DIR" 2>/dev/null | head -n 6 | tr '\n' ';' | cut -c 1-240)"
    report C8 PASS "$BACKUP_DIR [$listing]"
else
    report C8 UNKNOWN "$BACKUP_DIR absent (no backup taken yet, or storage not visible here)"
fi

# G1-G5 need a model turn or an update cycle; a shell script must
# not fake them. Exact prompts and pass criteria: scripts/device-proof-suite.md
report G1 UNKNOWN "manual: action-ladder scratch prompt (scripts/device-proof-suite.md)"
report G2 UNKNOWN "manual: first cache report after an update, hit >=90% (scripts/device-proof-suite.md)"
report G3 UNKNOWN "manual: keepalive 25m then 30m, <=1 output token, 50% budget (scripts/device-proof-suite.md)"
report G4 UNKNOWN "manual/CI: compaction fold threshold ~943,718 on 1M Ember (ProofSuiteTest pins it)"
report G5 UNKNOWN "manual: bounded-choice text cards, report-dump does not (scripts/device-proof-suite.md)"

if [ "$fails" -gt 0 ]; then
    echo "RESULT FAIL ($fails failing check(s); UNKNOWN is not a failure)"
    exit 1
fi
echo "RESULT PASS (no FAIL; UNKNOWN checks need privilege or a manual step)"
exit 0
