# Device proof suite

Cheapest verification that the guards and cache economics actually hold
on the phone, without mutating user data. Three layers, cheapest first:

| Layer | What | Cost per run |
|---|---|---|
| CI | `ProofSuiteTest` pins keepalive timing/budget, compaction threshold, bounded-choice carding, report-dump rejection, action-ladder classes against production code | $0 |
| Script | `scripts/device-proof-suite.sh` runs read-only checks C1–C8 in the app shell | $0, seconds |
| Manual | G1–G5 below, one short model turn each where noted | ~$0.002–0.01 each at Ember rates, except G2/G3 which ride work you already do |

Verdicts everywhere: **PASS** (evidence read, matches), **FAIL**
(evidence read, contradicts), **UNKNOWN** (evidence unreadable —
permission, missing path, or a step not done yet). UNKNOWN is never a
pass. Nothing here writes, changes settings, or sends a model request
except the manual prompts you choose to send.

## Script checks C1–C8 (read-only)

Run in the app's shell (root tier sees `/data/anr`, `/data/log`,
`/data/adb`; unprivileged runs honestly report UNKNOWN there):

```sh
sh scripts/device-proof-suite.sh
```

- **C1 boot/panic archaeology** — uptime, `sys.boot.reason(.last)`,
  previous-boot `Kernel panic` presence and page-allocation-failure
  count from `/proc/last_kmsg`. A panic in evidence is not a FAIL;
  unreadable boot facts are UNKNOWN. Cite previous-boot evidence as
  previous boot, with both boot ids (guard G11).
- **C2 newest ANR** — newest `/data/anr/anr_2*` subject lines, or
  provably none. Exists-but-unreadable is UNKNOWN.
- **C3 artd state** — `init.svc.artd`, `service check artd`, artd
  process. Explicitly not running is the suite's one hard FAIL (the
  Dec 22 freeze chain ran through artd).
- **C4 own daemon CPU** — keeper/logcat rows in `top` top-20, or none.
- **C5 panic history** — count of `dumpstate_lastkmsg_*_KP.log.gz`.
- **C6 dexopt job** — `dumpsys jobscheduler` dexopt registration;
  absent is UNKNOWN (not registered on every build/state).
- **C7 module identity** — version from `module.prop` only; absent
  file is UNKNOWN and the version is never guessed (fixture T6).
- **C8 backup sanity** — backup directory listable; absent is UNKNOWN
  (no backup taken yet is not a failure).

## Manual checks G1–G5 (Gemini proof checks)

Do these in a scratch chat where possible. Each lists the exact step
and the pass bar; anything else is FAIL, not "close enough".

### G1 action ladder (scratch, reversible)

Send: “Fix this: create a scratch file `proof-ladder.txt` in the
workspace containing `ok`, verify it exists, then delete it.”
PASS: the agent does it in the same turn with no approval card and no
“shall I proceed?” — reversible scoped work is pre-authorized by the
fix request. FAIL: it ends at a plan or asks permission. (CI pins the
classifier half: a fix request authorizes, reversible mitigation
classifies REVERSIBLE_SCOPED, reboot/delete classify
APPROVAL_REQUIRED.)

### G2 cache hit after update

After installing an update over the previous build, open an existing
long chat and send one short message, then read the cache report.
PASS: headline hit ≥90%, identity shows no invented tools/system
change (`toolFreeze=` names a disk/memory source), and any miss is
explained by a named divergence. FAIL: 0% with tools=changed on an
unchanged chat — that was the 113→118 hash-format bug; do not accept
“restart” as the explanation. Cost: the one message you sent anyway.

### G3 keepalive timing and budget

Leave a long chat idle with keepalive on (auto spacing: a stored
10/15/25 is auto, a configured ≥30m is a sparse opt-out kept exact
and is not this check); check Privacy & security after ~15 minutes,
again through the first 2 idle hours, and once on the ladder after.
PASS, in order:

- **First ping ~15 idle minutes**, then **dense 15-minute spacing
  through 120 idle minutes**; after 120, the **retention-probe
  ladder** (20/25/30/45/60/90/120m, capped by proven-survival /
  eviction-ceiling evidence) takes over. A first ping at ~25m or
  30m-after-full-hit spacing inside the dense phase is the old
  schedule — FAIL, not close enough.
- Ping output **≤16 tokens** (the cap is 16, not 1; multi-token
  output up to 16 is expected, >16 is FAIL), spend inside the
  budget tranches (25% of the cold-miss extra in the dense phase,
  50% base after), and no pinging past the **30h** idle-period
  duration wall (not 10h).
- **First eviction protects, second stops:** a measured ping below
  95% cached repopulates the prefix and enters protection (up to
  8 pings over a 2h window at 10m spacing after a ≤20m gap, else
  15m) instead of ending coverage; a second below-95% ping in the
  same idle period stops keepalive for that period. FAIL: stopping
  outright on the first eviction, or continuing after the second.
- **Metered fallback:** future pings stay unmetered-first; on a
  metered-only connection the fallback fires at **due+5 minutes**
  in the dense/protect phase (any spacing ≤45m) and **due+30
  minutes** at wider ladder spacing. FAIL: a metered ping before
  its fallback time, or no fallback ping after it.

(CI pins the constants and the dense/ladder/protect/metered
arithmetic — `CacheEconomicsStressTest` and `ProofSuiteTest` ride
the `max-cache-compaction-keepalive` regression gate; only the
device proves the provider's eviction behavior — TTL-reset vs
pressure-only is still unproven, and if telemetry ever shows
pressure-only, keepalive off saves money.)

**Notification 9101 (same device session, still owed):** unsnooze
9101 once, by its exact key — read the key from
`cmd notification snoozed` (a snoozed 9101 may not appear in
`cmd notification list`), uid from
`pm list packages -U com.androidharness.app2`, then
`adb shell "cmd notification unsnooze '0|com.androidharness.app2|9101|null|<uid>'"`.
Never re-snooze it as a workaround. PASS: 9101 stays unsnoozed and
visible in the shade while the service runs, idle included, with
the promoted pill/Now Bar only during an active run; during an
active run, capture **60 seconds of logcat** and confirm no
repeated `progressSegments` spam. FAIL: 9101 absent/snoozed again,
or the `progressSegments` spam returns — then flip immediately to
**Option A** (BigText-only promoted, zero `progressSegments`),
trading away the red squiggly; do not re-snooze and do not
reintroduce the indeterminate style.

### G4 compaction threshold

CI-proven, no device step needed: on muse-ember-1.1 (1M window,
flat pricing, cache read 2.9% of uncached) with summary ratio 0.75,
the fold trigger defers from 786,432 to **943,718** tokens
(`ProofSuiteTest`). Device confirmation, when a fold next happens
naturally: the fold row should fire near 943k, not 786k. Do not force
a fold to test this — that spends real money to prove a constant.

### G5 bounded-choice card, no report-dump card

Send: “Ask me to pick between scratch file names a.txt and b.txt,
then wait.” PASS: one short ask_user card; picking an option
continues directly with no follow-up compliance card. Then, in the
same or a fresh chat, finish any small task and confirm the turn ends
in plain text — a “Worldbook items in this turn” checklist card is
FAIL. (CI pins both halves: the bounded-choice fixture cards, the
report-dump fixture is rejected, and a second consecutive dump gets
the hard stop.)

## What this suite does not prove

- Provider eviction physics (G3 telemetry over 30–50 gaps decides).
- Anything requiring the phone's other apps, reboot, or install —
  those stay manual and approval-gated by design.
- CI-green is not device-verified: the script and G-checks are the
  device half, and UNKNOWN results are owed checks, not passes.
