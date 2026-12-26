# Keepalive telemetry: measuring the eviction curve

Keepalive now runs three phases. **Dense**: auto schedules (stored
interval 25m or less, or invalid) ping every 15m while idle elapsed
is under 120m. **Ladder**: past 120m the interval probes
20/25/30/45/60/90/120m by full-hit streak, capped by retention
evidence (5m evidence floor (ceiling-1 below a 6m ceiling) when evidence shows an eviction ceiling with
no proven survival). A user interval of 30m or more is a sparse
opt-out kept exact in either phase — `intervalMin` is the
authoritative spacing, `phase` only names the regime. **Protect**:
the first sub-95% hit no longer stops the schedule; that ping has
already repopulated the prefix, so keepalive protects it for up to
8 further pings inside a 2h window (10m spacing if the evicting
gap was 20m or less, else 15m), with the sunk repopulation cost
excluded from forward spend. A second eviction, or exhausting the
protection pings/window, stops until the next main turn. Spend is
capped by tranche — `capFraction` of the cold-miss extra is 0.25
under 120m idle; 0.40 from exactly 120m, 0.40 through 240m, 0.50 after, 0.60 only for
the proven overnight tranche — inside a 30h idle-period wall and
the rolling global cap. Output stays 16 tokens, thinking off.

None of this saves money unless provider eviction is a resettable
inactivity TTL. If eviction is pressure-only, no ping schedule
resets it and keepalive is a steady small loss. That is unproven
for Meta; the rows below decide it after ~30–50 idle gaps.

## Rows

Every ping, return, and stop logs one compact row. Numbers, enums,
and bounded tokens only — no session id, prompt text, or key
material can enter by construction, and identity fields are
sanitizer-allowlisted (`CacheDiagnostics.IDENTITY_FIELDS`).

- **Ping** (`HarnessCache` log): `event=ping
  idleSinceLastTouchMin prefixTokens cachedTokens outputTokens
  intervalMin appVersionChanged hitPercent costUsd phase
  scheduledGapMin actualGapMin repopulated repopulations
  forwardSpentUsd capFraction stopReason`
  (`stopReason=none` while the schedule continues; `scheduledGapMin`
  is omitted when no schedule was recorded). Idle counts from the
  last touch (main request or previous ping).
  `appVersionChanged` compares the versionCode that scheduled the
  idle period with the running build. `phase` is
  `dense|ladder|protect` **at send**, captured before the ping's
  own result is known: the evicting ping that triggers protection
  therefore logs `phase=dense|ladder` with `repopulated=1`, and
  only the pings after it log `phase=protect`. `scheduledGapMin`
  is the planned gap from last touch to this ping and
  `actualGapMin` the gap it actually survived
  (= `idleSinceLastTouchMin` here); their difference is scheduler
  lateness (Doze, worker delay). `repopulated=1` means this ping
  measured a sub-95% hit — it found the prefix evicted and
  repopulated it. `repopulations` is the cumulative count for
  this idle period after this ping. `forwardSpentUsd` is spend
  since the budget baseline: total spend before any eviction, and
  after a repopulation only the protection spend, the sunk
  repopulation cost excluded. `capFraction` is the budget tranche
  computed at this ping's post-ping decision.
- **Stop** (`HarnessCache` log): `event=stop` with the same fields
  (last ping's hit/cost/gaps when one ran; `scheduledGapMin`,
  `actualGapMin`, and `capFraction` omitted when no ping recorded
  them) and the bounded stop token — gate stops, failed pings,
  cap stops, second-eviction stops, protection-exhausted stops,
  cancels, and worker failures all log, not only successful
  pings. Unlike the ping row, a stop row's `phase` is evaluated
  at stop time, and its `repopulated`/`repopulations`/
  `forwardSpentUsd` repeat the record's last-ping state — do not
  sum them with ping rows.
- **Return** (usage-row identity in cache reports):
  `telemetryEvent=return;idleSinceLastTouchMin;appVersionChanged`
  beside `keepalivePings/keepaliveLastAgeMin/keepaliveLastHit/
  keepaliveLastCost/keepaliveStop/keepalivePriorStop/
  keepaliveStopCap/keepaliveIntervalMin/keepaliveFullHitStreak/
  keepalivePhase/keepaliveScheduledGapMin/keepaliveActualGapMin/
  keepaliveRepopulated/keepaliveRepopulations/
  keepaliveForwardSpentUsd/keepaliveCapFraction`
  and the usage row's input/cached/output tokens and prices, so
  hit% and cost are derivable. The `keepalive*` fields are a
  diagnostic snapshot read at return time, not phase-at-send:
  `keepalivePhase` is recomputed from the record and the clock
  when read (a dense idle period read after 120m, or an expired
  protection window, reads as `ladder`), while
  `keepaliveScheduledGapMin`/`keepaliveActualGapMin`/
  `keepaliveRepopulated`/`keepaliveCapFraction` are the last
  ping's persisted values (`-1` gaps and `0.000` cap fraction
  before any ping). Caveat: the return row's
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
not eviction), and reports per-phase row counts, the repopulation
total and scheduler lateness (mean/max `actualGapMin -
scheduledGapMin`, ping rows only, since stop/return rows repeat
the last ping). Rows with `phase=protect` are excluded from the
buckets and the cliff fit: they guard an already-repopulated
prefix at tight spacing after a known eviction, so their short
gaps and near-full hits do not measure the natural eviction
curve and would flatten it. The `repopulated=1` dense/ladder row
that triggered protection stays in — it is the eviction
observation itself. Verdicts:

- **CLIFF** — resettable TTL at the fitted gap; spacing must stay
  just under it. The dense 15m cadence only pays if the cliff is
  beyond ~15m, and ladder rungs beyond the cliff are eviction
  probes paid for by the protect phase, not coverage.
- **SMOOTH DECAY** — pressure-only; keepalive expected value is
  negative, turn it off and re-measure returns.
- **INSUFFICIENT** — fewer than 30 usable fit gaps (protect rows
  do not count); keep collecting.
