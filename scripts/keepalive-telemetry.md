# Keepalive telemetry: measuring the eviction curve

Keepalive Option C (first ping 25m, 30m after a full hit, budget
50% of the cold-miss extra, 10h cap, stop below 95% hit, 16-token
output, thinking off) only saves money if provider eviction is a
resettable inactivity TTL. If eviction is pressure-only, no ping
schedule resets it and keepalive is a steady small loss. That is
unproven for Meta; the rows below decide it after ~30–50 idle gaps.

## Rows

Every ping, return, and stop logs one compact row. Numbers, enums,
and bounded tokens only — no session id, prompt text, or key
material can enter by construction, and identity fields are
sanitizer-allowlisted (`CacheDiagnostics.IDENTITY_FIELDS`).

- **Ping** (`HarnessCache` log): `event=ping
  idleSinceLastTouchMin prefixTokens cachedTokens outputTokens
  intervalMin appVersionChanged hitPercent costUsd stopReason`
  (`stopReason=none` while the schedule continues). Idle counts
  from the last touch (main request or previous ping).
  `appVersionChanged` compares the versionCode that scheduled the
  idle period with the running build.
- **Stop** (`HarnessCache` log): `event=stop` with the same fields
  (last ping's hit/cost when one ran) and the bounded stop token —
  gate stops, failed pings, cap stops, eviction stops, cancels,
  and worker failures all log, not only successful pings.
- **Return** (usage-row identity in cache reports):
  `telemetryEvent=return;idleSinceLastTouchMin;appVersionChanged`
  beside `keepalivePings/keepaliveLastAgeMin/keepaliveLastHit/
  keepaliveLastCost/keepaliveStop/keepalivePriorStop/
  keepaliveStopCap/keepaliveIntervalMin/keepaliveFullHitStreak`
  and the usage row's input/cached/output tokens and prices, so
  hit% and cost are derivable. Caveat: the return row's
  `idleSinceLastTouchMin` counts from the last **main** request;
  when pings ran, the gap the prefix had to survive is
  `min(idleSinceLastTouchMin, keepaliveLastAgeMin)`.

## Analysis

```
adb logcat -d -s HarnessCache > keepalive.log   # and/or paste cache reports
python3 scripts/keepalive_decay.py keepalive.log
python3 scripts/keepalive_decay.py --self-test
```

The helper buckets hit% by effective idle gap, fits a step
(cliff) model against a linear (smooth decay) model, excludes
return rows whose prefix changed locally
(`divergenceClass != appendOnly` — those miss for local reasons,
not eviction), and verdicts:

- **CLIFF** — resettable TTL at the fitted gap; set the interval
  just under it. Option C's 25→30m only pays if the cliff is
  beyond ~30m.
- **SMOOTH DECAY** — pressure-only; keepalive expected value is
  negative, turn it off and re-measure returns.
- **INSUFFICIENT** — fewer than 30 usable gaps; keep collecting.
