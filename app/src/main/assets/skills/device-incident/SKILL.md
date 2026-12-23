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
5. Action ladder: read-only checks, then reversible mitigation with backup, rollback, live verification, no second confirmation when asked to fix. Ask only for install/update/reboot/settings/per-app battery/destructive/messaging/spending/protection changes, exact risk named. sed -i and setprop ctl.start are not automatically safe.
6. Bound shell output, spill retrieval, state omissions. Never recursive grep over /data/local/tmp.
7. Record structured incident memory: symptom, evidence path, boot id, pattern key, fix path, rollback, status, supersedes with timestamps for rules.
