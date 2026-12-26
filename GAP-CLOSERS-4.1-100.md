# Gap closers 4.1-100, deferred report

Status in 4.1-106 (versionCode 146): the 4.1-101 verifier false recheck
fix and every other implemented item below are carried forward; the
4.1-102 max-cache keepalive HTTP 400 fix, the 4.1-103 notification
9101 Option B static-segment change, and the 4.1-104 keepalive cadence
redesign (dense 15m fixed through 120 idle minutes, ladder
20/25/30/45/60/90/120 with a 5m evidence floor (ceiling-1 below a 6m ceiling), first-eviction
protection max 8 pings/2h with one repopulation per idle period and a
second-eviction stop, forward budget at 0.25/0.40/0.50 and 0.60 only
for proven overnight, pre-fire likely-cold $0 skip, metered due+5
dense/protect and due+30 wider ladder, stored-25 auto-migration to 15
with sparse 30m+ kept exact, legacy repopulate-stop re-arm once after
update only within 2h, telemetry phase/gap/repopulated/forward-spend/
cap-fraction fields, scroll polish, and tool schemas frozen out for
the chat with stub/tail-only loading) promote no item below. The
deferred list remains accurate and deferred in 4.1-104. Nominal
keepalive coverage is the 16th ping at 630 idle minutes, not overnight
at 1,570; no 22-minute TTL is claimed. Notification 9101 Option B
FAILED on device (4.1-103 unsnoozed, 60-second active-shade logcat:
851 progressSegments lines, 14.18/s; idle readback PROMOTED_ONGOING
plus progressSegments x1, mIsPromotion=false despite the Now Bar
chip, and nothing gates on mIsPromotion). Option A BigText-only is
implemented in 4.1-104, not pending: zero progress extras, idle
explicitly setRequestPromotedOngoing(false), active-to-idle forced
repost. Do not re-snooze 9101; device retest after install is owed. Device proof owed at
the end of the list is still owed, plus the false recheck case, the
keepalive HTTP 400 case, the 4.1-104 keepalive/tool-freeze/scroll
cases, and the 9101 Option A retest on device after install.

Implemented in 4.1-100: exit honesty (device-owner masked chain veto,
logcat partial output not ok, single bg_list failed/missing not ok,
shell structured exit), deterministic verification (cleanup fraction
spoof guard, masked check rejection, UNKNOWN keeps recheck, scoped
recovery, duplicate tool-call id queue, stricter read-only shell),
structured errors anti-thrash (internal ToolError code/retryable/next
action, classification prefers structured code, generic identical
structured failure blocks on third attempt), max cache (keepalive
exact-prefix store 3 to 8 chats with 24MB total cap), notification
snooze diagnostics (agent_runs/9101 readback classifier, posted-not-
visible most-likely-snoozed copy, channel settings deep link, export
enum), device forensics discipline (troubleshooting provenance:
versionCode, CI git head or unknown, capture time with offset,
timezone, device, Android release, ABI, package), named regression
gates (scripts/regression_gates.py over JUnit XML in release, PR, and
nightly workflows; zero-executed named class fails).

Deferred, with reason:

- Stage-status shell wrapper for silent masked failures: correct fix,
  changes execution semantics and cached tool description, needs its
  own decision. Heuristic notes remain.
- Full shell grammar parsing for verification, shell_background
  completion as verification evidence, goal/PR verification scoping,
  external-edit detection by tree hash.
- Persisting structured errors and breaker state across process death,
  MCP/plugin structured error protocol fields, rendering error codes
  into model-visible history bytes.
- Provider failure classifier unification, Retry-After preservation
  through key rotation/fallback, turn-scoped total-send budget.
- Memory/deferred-index delta-only stable-section commits, volatile
  tail planner/todo dedupe, deferred preload price scaling, keepalive
  for Spark/Wonder (needs explicit spend authorization or dollar cap),
  cold-send repricing with summary model and retained budget.
- Warm compaction captured-tail duplication: append-only exact capture
  is the max-cache behavior; truncating the captured tail would change
  sent prefix bytes and cost more than the bounded duplicate tail.
- NotificationListenerService true snooze list/expiry, id rotation,
  shade companion, cancel-and-repost: heavy permission surface or
  rejected by the OG notification restore.
- Whole-turn copy completeness manifest and missing-result markers,
  provider debug provenance header, embedded head in every export.
- Device proof owed: keyboard, question scale, notification snooze
  readback plus 9101 Option A retest after install: idle/active
  dumpsys and 60-second logcat expecting zero progressSegments and
  idle not PROMOTED_ONGOING (do not re-snooze 9101; Option B already
  failed at 851 lines/60s, 14.18/s), cache keepalive coverage, breaker behavior on real
  repeated failures.
