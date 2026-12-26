# Gap closers 4.1-100, deferred report

Status in 4.1-103: the 4.1-101 verifier false recheck fix (a recheck
is no longer owed when the recorded check evidence already proves the
result) and every other implemented item below are carried forward
unchanged in behavior. The 4.1-102 max-cache keepalive HTTP 400 fix
does not promote any item below, and the deferred list below remains
accurate and deferred in 4.1-102: no deferred item is promoted by
4.1-102, and the device proof owed at the end of the list is still
owed, plus the false recheck case and the keepalive HTTP 400 case on
device.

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
  readback on the snoozed device, cache keepalive coverage, breaker
  behavior on real repeated failures.
