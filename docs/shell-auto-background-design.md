# Shell auto-background on hang-guard idle limit — recheck 2026-12-23

Pattern under evaluation (Claude Code): a foreground command that exceeds
its limit is moved to background instead of killed; the agent is notified
and waits via the task list. Here: on `HangWatchdog.hung()` with the
process still alive, detach into `BgProcessStore` and return a bg id the
model waits on with one `bg_list wait_seconds` call.

## Verdict: still no clean seam; not implemented

Rechecked against the current tree (post-extraction, 4.1-80 base). The
blockers are structural, per tier:

1. **No adopt-existing-process API.** `BgProcessStore.start()` spawns a
   *new* monitored command (`backgroundCommand` wrapper writes the exit
   file; stdout/stderr redirect to the log file at spawn). Nothing can
   register an already-running process: no entry creation from a live
   `Process`/pid, no exit-file wrapper around a command already running,
   no log redirection for fds already connected to pipes.
2. **App tier (`ShellTierRouter.runApp`) owns the process end-to-end.**
   Gobbler threads drain pipes into `StringBuffer`s; the `finally` block
   kills the group on any exit path so cancellation/steering terminate
   the command before RunManager finishes. Detaching means: gobblers keep
   running past the tool call writing to a log file, a watcher thread
   records exit code/termination into the store, the finally-kill is
   suppressed only for the detached case, and user stop/steer semantics
   change (stop must not kill a job the model was told is backgrounded;
   `bg_kill` becomes the only stop). All doable, none present.
3. **Privileged/root tiers run in another process.** Shizuku/root execute
   via AIDL (`HarnessUserService` runs its own watchdog and returns a
   result; `spawnDetached` exists for bg starts). The foreground call
   holds no handle it can convert: detaching needs a new AIDL verb
   ("stop waiting, keep running, report exit later") plus exit recording
   inside the service, across Shizuku, root, and Dhizuku variants.
4. **SSH tier** similarly holds a channel, not a detachable local job
   (`SshJobs` starts detached jobs; foreground `remote.run` cannot
   convert mid-flight without a remote-side wrapper protocol).
5. **Safety semantics differ from Claude Code's case.** The commands
   that hit the idle limit here are often device-state mutations
   (network rules, locks) where the hang-kill + SIGTERM grace is the
   bounded-blast-radius choice; silently continuing them unsupervised
   past the point the model declared (total timeout still bounds, but
   the model may start dependent work believing the step finished or
   failed). Auto-background would need the tool result to be
   unmistakably "still running, id=N, wait before dependent steps" and
   LoopGuard/evidence handling for a not-yet-finished mutation.

Partial app-tier-only implementation was rejected: behavior would differ
by tier invisibly to the model (same command auto-backgrounds as app
uid, hang-kills under Shizuku/root), and the device case that prompted
this (poll loop over a privileged re-apply) is exactly the tier it
would not cover. The poll-counter fix removes that case's false kill
without changing kill semantics.

## What would unblock it

- `BgProcessStore.adopt(process, pid, command, cwd, sessionId, logSink)`
  for the app tier + gobbler-to-log handoff + exit watcher.
- AIDL detach verb + in-service exit recording for privileged/root.
- Tool-result + LoopGuard semantics for detached mutations.
- Device verification per tier (orphan cleanup on app death differs:
  app-tier children die with the app; privileged survive).

## Adopted / rejected from the same research pass

Adopted in the poll-heartbeat slice:

- **Heartbeat from the work loop, number must change** (stale progress =
  spinning): advancing-counter template tracking; identical repeats,
  decreasing/random numbers (poisoned template), and heartbeat/elapsed
  words still die. Idle window 180s at 600s total is ~12x the 15s poll
  interval, comfortably past the 2-3x-interval threshold guidance.
- **Child CPU/IO, not just stdout novelty**: group CPU ticks already
  counted; group storage IO (`/proc/<pid>/io` read_bytes+write_bytes,
  >=16KiB advance) now also resets the idle window. Unknown IO
  (other-uid) is treated as unknown, not flat.
- **Layered timeouts**: already inner idle limit (half total, clamped
  60-180s) < outer total timeout; SIGTERM grace before SIGKILL already
  in `KillEscalation`. No change needed.

Rejected / not applicable:

- **Artefact mtime polling**: the watchdog does not know which files a
  command writes; guessing paths (cwd scan) is noisy and racy. Declared
  artefacts would need a new tool parameter (settings/schema surface)
  for a case IO-byte progress already covers when the child writes
  storage. `shell_background` log mtime remains visible via `bg_list`.
- **Child liveness as progress**: `groupHasLive` proves existence, not
  work; a sleep loop is alive. Liveness alone must not reset the guard.
