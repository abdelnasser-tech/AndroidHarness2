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
