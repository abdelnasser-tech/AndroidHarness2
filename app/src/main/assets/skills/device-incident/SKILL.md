---
name: device-incident
description: Device freeze, reboot, panic, ANR. Memory first, boot-tagged evidence, action ladder.
category: android
---

# Device incident

On demand only. No always-on worldbook, no per-turn preflight.

## Procedure
1. Incident memory first: search memories/worldbook for prior incidents, mistake log, protected daemons/processes, device quirks. Cite matches or none.
2. Tag evidence by boot: boot_id, kernel uptime, wall clock. Separate incidents by date and boot. Previous-boot evidence is labeled previous boot with both ids.
3. Parallel batches: uptime/btime/boot reason, dropbox, tombstones, ANR subjects and blocked stacks, preserved panic captures, dmesg, exit-info, memory/PSI, thermal, jobscheduler triggers, module.prop versions, service.d scripts, daemons and CPU. Audit AH2 and its own scripts/daemons/log spam first.
4. Label VERIFIED, INFERRED, UNPROVEN. Never transfer a prior boot's blocked stack to a later panic without same-boot evidence.
5. Action ladder: read-only checks first. When the user asked for a fix or diagnosis, that request is the authorization for a reversible, scoped mitigation — deploy it and verify it live in the same turn without a second confirmation (restart your own keeper/component/script, clear your own cache, toggle your own component off and back on, re-run a probe), with backup and rollback where state changes. A prepared script or plan left undeployed is not closure. Reserve approval for install/update, reboot, settings/per-app battery/protection changes, destructive or irreversible actions, and external effects (messaging, spending, publishing, pushing), exact risk named. The harness approval policy still decides any required approval card; never add your own text confirmation gate in front of a reversible scoped step, and never treat this ladder as loosening shell approval matching. sed -i and setprop ctl.start are not automatically safe.
6. Bound shell output, spill retrieval, state omissions. Never recursive grep over /data/local/tmp.
7. Record structured incident memory: symptom, evidence path, boot id, pattern key, fix path, rollback, status, supersedes with timestamps for rules.

## Sweep upgrades
- Exclude the harness itself first: record own PID/package and filter self-echo lines out of logcat and top before ranking offenders. AH2 log spam is a finding, not background noise.
- Charging path: if dumpsys battery says Discharging while plugged in (AC/USB/wireless present), name the charging-path block explicitly (store mode, charge limit, cable/port, thermal) before blaming apps for drain.
- Map system servers to clients: surfaceflinger, audioserver, and bluetooth CPU is attributed through dumpsys (SurfaceFlinger layer stats, audio playback tracks, bluetooth manager) to the client app driving them. Never kill playback or protected daemons to test attribution.
- Delta baseline: after a clean boot or thermal Status 0, snapshot top/ps/wakelocks to /data/local/tmp as the baseline; later sweeps report deltas against it, not absolutes.
- Wakelocks held over 30 minutes get inline ps liveness for the holder PID (alive, state, CPU time) in the same report, so a dead holder is not reported as an active drain.

- WifiNetworkFactory or similar log samples: capture the verbatim log line with timestamp and PID, or label the claim unproven. A paraphrased sample is not evidence. A verbose system_server wifi log loop on a network the user is connected to and using (for example his gym network) is system verbosity, not user fault. Never toggle wifi or radios, never forget or disable auto-join for a currently connected network the user uses, and ask before any network change.
- Charging rejection checks: verify charger online state first (dumpsys battery plugged type, power supply online nodes) before concluding the device rejected charging; Discharging while plugged with charger online is a charging-path block, charger offline is a cable/port/source problem.

## Same-boot artifact ownership
- /proc/last_kmsg is always the previous boot.
- /data/log/dumpstate_lastkmsg_*_KP.log.gz is from the boot that ended in that panic.
- /data/anr/anr_<timestamp> and /data/tombstones/* belong to the boot running at that timestamp.
- When artifacts disagree on boot, write both boot ids and say which boot the fault belongs to. A fix verified against boot A does not close a fault in boot B. Write the closure and the remaining gap in the same paragraph.

## Final answer contract
Lead with the outcome. Then, in order: what was verified and how, what is
inferred or unproven, what changed with rollback, and the exact next step
or device check owed. Never end on status only, never claim closure from
a previous boot's evidence, and name any safe next step you did not run
with the reason.

## First-Pass Diagnostic Gates (mandatory before acting)

1. **Incident memory first**
   - Before probing live state, recall matching prior records (for example: `cpufreq_limit` disable scripts, `.nomedia` coverage, SQLite custom triggers, `content delete` behavior, permanent D-state kernel threads, protected daemons).
   - Never assume a previous workaround or root script is still inactive after a reboot or update.

2. **Power accounting before `top` (heat & drain)**
   - Pull these read-only facts before naming any app culprit:
     - `ThermalStatus`, skin/battery temp, `thermal_pwrlevel`, `max_clock_mhz`, `cpufreq_limit` in `/proc/modules`.
     - 10 samples (1s apart) of `capacity`, `charge_counter`, `voltage_now`, `current_now`, and computed watts (`V * A`).
     - `dumpsys batterystats --charged` breakdown (Screen, Mobile radio active, Wi-Fi, Bluetooth, top UIDs).
     - Cellular RSRP/RSRQ/band (read-only; never toggle radios without explicit user approval).
   - Modem transmit heat does not show up in Linux `top` CPU%.

3. **No single-frame, wrong-PID, or raw-`loadavg` blame**
   - Never blame an app from one `top` frame, log presence, or raw `loadavg`.
   - Count permanent D-state kernel threads and subtract them from `loadavg` when estimating runnable load.
   - Use the multicore scale (`800%` on 8 cores). If listed apps sum far below sustained heat/drain, say so and look at modem, display, GPU, or prior bursts.
   - Always label and exclude AH2's own root/measurement PID separately from the app's main/RenderThread PIDs.

4. **Self-load guard**
   - Combine read-only checks into one lightweight batch. Do not run repeated back-to-back heavy sweeps that heat the phone and contaminate the measurement.

5. **Claim labeling**
   - Tag every finding strictly as `VERIFIED` (direct tool output from this turn), `INFERRED` (deduced from verified data), or `UNPROVEN` (not yet measured). Never hide a child failure behind a wrapper `exit 0`.

6. **Staged proof before any live mutation**
   - For system DBs or protected files: read-only probe first (`ls -laZ`, `uid:gid`, `chmod`, mount namespace view, optional `-wal`/`-shm`, `.nomedia`), offline copy edit, `PRAGMA integrity_check`, exact row-count diff, saved rollback backup + SHA-256, and explicit user go-ahead before swapping live.
   - For MediaStore: index rows only. Never use `content delete` (Android deletes the real file).
   - For SQLite files containing `_INSERT`/`_UPDATE`/`_DELETE` triggers: check `sqlite_master` first; note Python `sqlite3` supports no-op `create_function` hooks while stock `sqlite3` CLI does not.

## Freeze-test protocol gates (v4.1-153)
- Expected-nonzero probes (pm path/appops/pidof absent package) are data, not deterministic failure, when baseline succeeds. Name probe rc vars clearly.
- Independent read-only recount stages need no chain warning; dependent stages use && or set -e subshell.
- DB swap: stop owner, confirm absent, abort on respawn before WAL/SHM removal or placement. Never swap under live provider.
- Package freeze: save exact enabled state (0 default,1 enabled,4 disabled-until-used), restore exact state and verify, not blanket pm enable.
- Recount protocol: restart, +60s, +10m required unless early row return explicitly makes timers moot.
- Blocked todo: recheck gate against latest evidence and refresh status/reason same round.

## Audit diagnostic helpers (v4.1-157)

Chain shape: independent read-only audit stages joined by semicolons
(dumpsys, `content query`, pidof, cat, grep, head, labels, pipelines,
harmless `2>/dev/null`/`2>&1`) need no chain warning and one absent
probe does not mask the rest. Mutating stages (`content delete`,
`dumpsys battery set`, `settings put`, write redirects) and dependent
stages (a later stage expanding a variable an earlier stage assigned,
cd/export/set state) keep the warning: join those with && or a
set -e subshell. Validate a substitution PID before arithmetic or
kill with a case check covering empty AND non-digits, for example
`case "$pid" in ''|*[!0-9]*) echo bad pid >&2; exit 1;; esac`.
A pattern without the empty alternative still lets empty input slip.

### Namespace-first DB copy, full table list
Try the init namespace first; an app-namespace view can show a missing
or empty DB that is not the live one. Copy DB plus -wal/-shm as one
set to an offline destination, hash it, and inventory the copy
read-only. Report the FULL table list with a row count for every
table. Never sample tables and never cap the inventory.

```sh
INIT=/proc/1/root/data/user/0/<pkg>/databases/<db>
LOCAL=/data/user/0/<pkg>/databases/<db>
DEST=/data/local/tmp/db_copy
ls -laZ "$INIT" "$INIT-wal" "$INIT-shm" 2>&1
ls -laZ "$LOCAL" "$LOCAL-wal" "$LOCAL-shm" 2>&1
if [ -f "$INIT" ]; then SRC="$INIT"; SRC_NS=init;
elif [ -f "$LOCAL" ]; then SRC="$LOCAL"; SRC_NS=local;
else echo 'db_copy=UNPROVEN source_missing_in_both_namespaces'; exit 2; fi
echo "db_source_namespace=$SRC_NS src=$SRC"
mkdir -p "$DEST" || exit 3
for suffix in "" "-wal" "-shm"; do
  if [ -f "$SRC$suffix" ]; then cp "$SRC$suffix" "$DEST/<db>$suffix" || exit 4; fi
done
sha256sum "$DEST/<db>"
python3 - "$DEST/<db>" <<'PY'
import sqlite3, sys, urllib.parse
p = sys.argv[1]
c = sqlite3.connect('file:' + urllib.parse.quote(p) + '?mode=ro', uri=True)
print('integrity_check=' + str(c.execute('PRAGMA integrity_check').fetchone()[0]))
tables = [r[0] for r in c.execute(
    "SELECT name FROM sqlite_master WHERE type='table' "
    "AND name NOT LIKE 'sqlite_%' ORDER BY name")]
print('table_count=%d' % len(tables))
for t in tables:
    n = c.execute('SELECT COUNT(*) FROM "' + t.replace('"', '""') + '"').fetchone()[0]
    print('table %s rows=%d' % (t, n))
print('full_table_list=' + ','.join(tables))
PY
```

Offline copy only; the live DB is never opened or written. If the
owner was running, the WAL set may be torn: quiesce the owner or
repeat the copy and compare sha256 and size before trusting counts.

### Samsung store_mode: read the node
Strictly read-only diagnostic. Evidence is the sysfs node itself.
Module config files and last_check absence prove nothing about the
node. Read it, never write store_mode, batt_slate_mode, or test_mode
to clear a latch or for any other reason, and never run a Launch
Compatibility Check, which writes those charging nodes.

```sh
echo 'store_mode_evidence=node_read_only strictly_read_only never_write_store_slate_test_nodes never_compat_check'
for node in /sys/class/power_supply/battery/store_mode /sys/devices/platform/battery/power_supply/battery/store_mode; do
  if [ -e "$node" ]; then echo "store_mode_node=$node"; ls -l "$node"; echo "store_mode_value=$(cat "$node" 2>&1)"; fi
done
dumpsys battery | grep -E 'AC powered|USB powered|Wireless powered|status:|level:|present:' | head -n 20
```

No node means `store_mode=UNPROVEN`, not inferred from module files.
Value 1 is a charging-path block candidate; a latched value did not
clear by rewriting 0, so the reboot decision is the user's.

### Deep sleep evidence route
Kernel suspend_stats first. When it is unavailable, dumpsys power,
dumpsys battery, and dumpsys batterystats are alternatives for
context only. Screen off, doze, or a flat battery line do not prove
suspend: label deep sleep UNPROVEN unless a suspend_stats success
delta, or wall clock advancing more than kernel uptime over a
screen-off interval (uptime pauses in suspend, wall does not),
proves it. Dumpsys-only evidence is INFERRED at best.

```sh
echo "wall=$(date +%s)"; echo "uptime=$(cat /proc/uptime)"
for f in /sys/kernel/debug/suspend_stats /d/suspend_stats /sys/power/suspend_stats; do
  if [ -r "$f" ]; then echo "suspend_stats=$f"; cat "$f"; fi
done
dumpsys power | grep -i -E 'mWakefulness|wake lock|wakelock|suspend|doze|mHolding' | head -n 60
dumpsys battery | head -n 30
dumpsys batterystats | grep -i -E 'suspend|doze|screen off|wakeup|deep sleep' | head -n 60
```

### Bluetooth bonded delta and flap
Take at least two bounded samples; one sample proves no delta.
Compare bonded sets by device, report added and removed by name
(mask MAC addresses in the final report), and call flap only on
oscillation: bonded count direction reverses, a bond leaves and
returns, the bluetooth PID turns over at least twice, or the adapter
state toggles at least three times. A bond present then absent is
removed and owed a re-pair. Never toggle Bluetooth, unpair, or
restart the stack as a diagnostic.

```sh
i=1
while [ "$i" -le 3 ]; do
  echo "sample=$i wall=$(date +%s) bluetooth_pid=$(pidof com.android.bluetooth)"
  out=$(dumpsys bluetooth_manager)
  printf '%s\n' "$out" | grep -i -E 'adapter state|state:|bonded|enabled' | head -n 80
  i=$((i + 1))
  [ "$i" -le 3 ] && sleep 5
done
logcat -d -t 200 | grep -i -E 'bluetooth.*(crash|died|fatal)|com.android.bluetooth.*died' | head -n 20
```

### GPU max semantics, one batch
Read thermal_pwrlevel, cur/min/max clocks, devfreq governor, and
ThermalStatus together in one batch, with gpu_available_frequencies
for the hardware ladder. max_gpuclk and devfreq max_freq are the
current ceiling under active votes, not the hardware maximum and
not by themselves a governor cap. thermal_pwrlevel is inverse:
higher level means a lower clock ceiling. Cur below max means the
ceiling is not limiting that sample. Any missing field makes the
cause UNPROVEN; name no cause from max or pwrlevel alone.

```sh
base=/sys/class/kgsl/kgsl-3d0
for f in thermal_pwrlevel gpuclk min_gpuclk max_gpuclk num_pwrlevels gpu_available_frequencies gpu_busy_percentage devfreq/cur_freq devfreq/min_freq devfreq/max_freq devfreq/governor devfreq/available_governors; do
  if [ -r "$base/$f" ]; then echo "$f=$(cat "$base/$f")"; else echo "$f=UNAVAILABLE"; fi
done
dumpsys thermalservice | grep -i -E 'thermal status|status:|skin|battery' | head -n 40
dumpsys battery | grep -E 'level:|temperature:|status:' | head -n 10
```

### Fossify folder sets: included vs ever_shown
SharedPrefs `<set>` values live in the `<string>` children, never in
the set element's own text (pretty-print whitespace). Reading the
element text reads a populated set as empty. `included_folders` is
the restriction: absent or empty means ALL folders (no restriction),
non-empty means restricted to exactly those folders.
`ever_shown_folders` is history, not a restriction: report its count
only, never dump its path list.

```sh
python3 - /data/user/0/<pkg>/shared_prefs/<prefs>.xml <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
def set_values(name):
    el = root.find("set[@name='%s']" % name)
    if el is None:
        return None
    # Values are the <string> children; el.text is whitespace.
    return [c.text or '' for c in el if c.tag == 'string']
included = set_values('included_folders')
ever = set_values('ever_shown_folders')
if included is None:
    print('included_folders=absent (default empty: ALL folders, no restriction)')
elif not included:
    print('included_folders count=0 (empty: ALL folders, no restriction)')
else:
    print('included_folders count=%d (restricted to exactly these folders)' % len(included))
    for v in included[:20]:
        print('included_folder=' + v)
    if len(included) > 20:
        print('included_folders omitted=%d of %d' % (len(included) - 20, len(included)))
if ever is None:
    print('ever_shown_folders=absent')
else:
    print('ever_shown_folders count=%d (history only, counts only, not a restriction)' % len(ever))
PY
```

### Background am/appops binder failure: foreground fallback
`Failed transaction`, DeadObjectException, or
TransactionTooLargeException from `am`/`appops`, above all from a
background job, is a binder route failure: the call did not
complete, so it proves nothing about the target package or op, and a
mutating command may or may not have landed. Do not retry the same
background route. Verify current state read-only, then run one
bounded foreground shell fallback at the same access tier if still
needed.

### Sleep sampling: chunks of at most 60s
One long silent sleep has no output and no CPU, so the hang guard
kills it as hung. Split sampling waits into sleep chunks of at most
60s, sample between chunks, and print an advancing
`progress: elapsed/total` line each chunk. For waits that do not
need in-shell sampling, use shell_background plus one bg_list wait.

```sh
total=600
elapsed=0
while [ "$elapsed" -lt "$total" ]; do
  echo "progress: $elapsed/$total"
  echo "wall=$(date +%s) uptime=$(cat /proc/uptime)"
  remaining=$((total - elapsed))
  chunk=$remaining
  [ "$chunk" -gt 60 ] && chunk=60
  sleep "$chunk"
  elapsed=$((elapsed + chunk))
done
echo "progress: $total/$total"
```

## Root-source one-pass protocol (mandatory, no relay back-and-forth)

Before naming a root source, and before asking the user anything about
a stray, stuck, or hot process, complete every step below in the same
turn. A partial pass that ends in a question the evidence could have
answered is a failed investigation.

1. **Incident memory first.** Recall prior incidents, mistake log,
   protected daemons, and known module/script behavior for this
   device before probing. Cite matches or none.
2. **Preserve evidence before any kill.** Capture, read-only, for the
   suspect PID and its parent: full argv (`/proc/<pid>/cmdline`,
   NULs shown), fd targets with pipe inodes (`/proc/<pid>/fd`,
   `pipe:[inode]` pairs identify the other end), start time
   (`/proc/<pid>/stat` field 22 plus `/proc/stat` btime, converted to
   wall clock), the full ancestor chain to init with uid, cmdline,
   and start time at every level, environ discriminator keys only
   (whitelist: markers that identify the spawning route, never dump
   secrets or tokens), cwd, session, process group, controlling tty,
   wchan and kernel stack where readable. This evidence dies with the
   process; capturing it after a kill is impossible, so capture
   first, mutate later.
3. **Route discrimination table.** Compare every plausible spawning
   route on uid, ancestry, environ markers, cwd, and session, and
   mark each route ruled in, ruled out, or unproven with the field
   that decided it: AH2 app process, AH2 root shell, Shizuku,
   Dhizuku, AH2 background jobs, Termux, Operit, ADB shell, and app
   libsu root shells (module apps and root managers). Ancestry to a
   named package or module (for example a `zx.azenith` ancestor)
   pins the route; uid 0 alone pins nothing.
4. **Timeline window search.** From the computed start wall-clock,
   search the window around it: workspace files, saved tool outputs,
   module scripts, and `service.d` scripts for the exact command
   idiom. Search the exact idiom across scripts before calling
   anything a diagnostic leftover; an idiom found in a module script
   is that module's process until proven otherwise.
5. **CPU math, average versus snapshot.** `TIME+` divided by process
   age is a lifetime average; a `top` percentage is a snapshot.
   Never claim continuous burn from `TIME+` alone, and never claim
   idle from one snapshot. Report both numbers with their windows,
   and sample at least twice before ranking heat contribution.
6. **Verdict discipline.** Label VERIFIED, INFERRED, UNPROVEN. Name
   the exact spawner only when ancestry, environ, or idiom search
   pins it. Otherwise narrow to route plus start window, and name
   the specific evidence that would die with a kill, having already
   captured it in step 2.
7. **Approval last, via ask_user.** Only after evidence capture,
   present kill or leave options through the ask_user card, options
   as plain strings with the recommended option first, each option
   naming exactly which PID dies and what stays untouched. Never a
   numbered text list.

Regression fixture (Dec 31, 2026): a stuck `tr \0` filter process,
parent shell unknown, presented to the user as a numbered kill
choice with the spawner unidentified. Under this protocol the first
pass captures argv, pipe inodes, start time, and the ancestor chain,
which identifies the `zx.azenith` ancestry immediately, route table
rules the other shells out, idiom search finds the module script,
and the user gets one ask_user card with the root source already
named instead of a relay of follow-up questions.
