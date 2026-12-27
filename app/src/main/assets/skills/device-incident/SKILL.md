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
