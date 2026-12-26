# AndroidHarness2 continuation summary — 2026-12-24 ~14:29 CST

Historical note added 2026-12-25: the shipped-state, next-steps, and
currently-working sections below are the Dec 24 snapshot and are
superseded by the appended 4.1-98 to 4.1-102 updates at the end of this
file. Do not act on the PR, watcher, or round numbers in the snapshot.

## User / standing rules
- GitHub `abdelnasser-tech/AndroidHarness2`, package `com.androidharness.app2`, arm64-v8a only, minSdk26 target36. Phone Samsung SM-S938U. Timezone America/Chicago. No name given; don't use handle as name.
- Fix+merge yourself once CI green, deliver signed APK in this chat. Never debug build. APK named `AndroidHarness2-4.1-NN-arm64-v8a.apk`, version bump every build.
- Exactly 10 builders, continuous, kill/reassign least productive if new work mid-round. Top priority max cache hit/save money; tool failures cost money: precheck, no blind retries, quadruple-check claims vs empirical sources.
- Git over SSH only for push/merge (key `~/.ssh/id_ed25519` added by user; `GIT_SSH_COMMAND='ssh -F /home/hatch/.ssh/config'` routes proxy-connect to ssh.github.com:443). PR creation + CI logs + workflow dispatch via signed-in browser task `browser-task:0e426df0-5a42-5a05-8651-a9bae5a9951c` (may expire; start new). Never connector writes (approval cards). No credentials in chat/memory.
- No local JDK: CI is compile/test gate. Prechecks: XML parse, locale parity 22 locales, escape `$` in Kotlin test literals (`\$alloc` single backslash; `\\$` breaks), internal-type exposure, source-pin literals vs comments (bare-word pins false-positive on comments — strip comments/narrow pin).
- Watcher: `python3 ~/workspace/reviews/watch-pr.py <PR> <since-UTC>` background; parameterize PR correctly.
- Branding: dark tile white AH red line, "AndroidHarness 2". QuestionCard vanilla freeze (no summary/redesign; rich cards ours 4.1-68, chrome vanilla).
- YWM Keyboard separate chat cc452df0-901c-4122-92de-e6ffe33b518f, repo ywmkeyboard; route wrong-chat material there. Memory UI: categories closed default, edit dialog/box bigger (done r11).

## Shipped state
- 4.1-97 in flight Dec 24, 2026 late CST: cold-cache dialog removed, auto cheapest expected-cost send vs compact-then-resend (8-turn horizon, compaction summary request+output+cold post-fold priced, material saving gate), Meta reasoning summary Detailed unchanged. Keepalive due/overdue execution fix: future background unmetered, due-at-enqueue connected, +30m metered fallback, duplicate due guard. Exactly10 builders. Device owed install over96, cold Ember auto-send no dialog, expensive auto-compact resend attachments, keepalive ping on 5G.
- 4.1-96 shipped Dec 24, 2026 evening CST: main d7a8ad29, run 51716309885 success, release v4.1-96, versionCode136, SHA256 18a89d636e1a3521a0dfb5268a2a8de1008db75ec89e6e4f8dab9b98f76c19f4.
- 4.1-96 in flight Dec 24, 2026 evening CST: cache healthy restart append 96.95% exact row (324340/334528, msg[141] 166->169 distance25) and 98.79% row no longer problem; root cause restart suppression strict tail16 vs history healthy-append32, fix bounded append proof plus 98%+/2% share tier, exact tests. Notification: user ordered go back OG; restored upstream Sanuu7/AndroidHarness builder/channel/style exactly (agent_runs IMPORTANCE_LOW, id9101, ongoing Stop card, promoted indeterminate ProgressStyle active Android16+, short text fallback 10, plus extra Healthy/phase/progress/watchdog subtext and big text, red accent), no group/companion/canPost/Samsung extra/priority/visibility/channel experiments. Whole-turn evidence 9101 had been snoozed until 2027-01-23 categories all on. Exactly10 builders. Device owed install over95, idle shade, active expanded shade+Now Bar OG style, Stop, cache restart rows omitted.
- 4.1-95 shipped Dec 24, 2026 evening CST: main 6a1013c3, run 51708869282 success (test/assemble/sign/gate/publish), release v4.1-95, APK 51,979,751B SHA256 230f50e22c5317852cb1b638892ef4c84bc5302a22d67be0c21d512e66d0e17e, versionCode135, arm64-v8a only. Contents: white pill ring removed (red squiggly/count stay), healthy 97.39 restart-append cache omitted, verifier chain recheck + recovered summary counts, todo pairing baseline, notification agent_runs_v4 HIGH + summary-less group deleted (idle ungrouped shade card, promoted active only, posted/importance/group diagnostic), shell masked chain error, tool_search partial/no-match errors, daily backup missed-midnight catch-up, long-message reading anchor preserved. Device tests owed: pill, idle/active shade + Now Bar, cache restart, summary recheck, scroll fling, backup catch-up.
- 4.1-90 delivered in chat 2026-12-24 12:25 CST, signed, 69,872,343B, SHA256 b9de381cd92d6026ca824ad42c055f550af54e4c9b086db4f80b269964ec5dfe, GitHub Release v4.1-90 + .sha256. User running 90 (appVersion130). Not device-verified beyond user use.
- Merged since: 91 PR#23 290884fc; 92 PR#24 merge 95ba3f17; 93 PR#25 b0169773; 94 PR#26 70033582; 95 PR#27 44bfe476. No releases 91-95 yet — release latest only.
- IN FLIGHT: PR #28 4.1-96 round13 branch ah2-r13int commit 7224d8db, CI watcher proc_5572d5c96c38 since 2026-12-24T20:25:00Z. Round14 coordinator 88c159e3 running exactly10 base ah2-r13int.
- Local clone ~/workspace/reviews/ah2-main. Patches ~/workspace/reviews/rNN-*.patch, reports ah2-rNN-reports/, copies ah2-rNN-1..10.

## Rounds 9-13 contents (merged/integrating)
- r9/92: R8 keeps, cold adoption, subagent isolation, grant scoping, plugin quarantine, dep-pins generation+signing gate, device-smoke 8 classes, queue UX, policy recovery, Meta cost table.
- r10/93: models.dev nullable cache rates, /compact user_blocked gate, queue card, MCP grant binding, keepalive ping REPLACE bug, legacy packaging ~52MB (tradeoff install extraction — flag user), update snooze, shell bg fixes, file_history UX, Tavily keyless search.
- r11/94: Tasks panel 24dp slot, memory closed+bigger, Copy Only-fails, SEARCH RETRY RULE enforcement (LangSearch keyed-only verified, free key user action) + memory dedupe, mid-history tool mutation culprit (warm truncation cumulative gate) fixed, exit-code plain notes, Tavily keyless extract, queue badge 48dp, pins/smoke fail-capable, cost honesty.
- r12/95: tool output JSON unescape display, chained-shell note+verification NOT_RUN, LangSearch disclosure, composer 48dp, provider attribution DBv33, memory outside-tap, subagent hybrid unshard, bg log rotation/SSH prune, MCP OAuth digest binding (1 re-auth), Sora inputType, Ember1.0 tier pricing.
- r13/96: keepalive wall 10h->30h (872k cold fixture), QuestionCard vanilla freeze pins, legacy tier, composer textfield 48, bg daemon detection, LangSearch trio card, fieldOrder stability, update/smoke fixes, auto-continue risk gate (destructive never auto), R8 JNI keep + 16KB alignment CI gate (may fail first run naming .so — fix legitimately).

## Round14 slices (running)
1 auto-scroll yank pinned-only; 2 copy export timestamps/durations; 3 shell-script edit sh-n precheck; 4 bg wait burn; 5 QuestionCard/auto-continue prompt line; 6 Tavily trio confusion; 7 fieldOrder diagnostic; 8 keepalive spacing budget; 9 legacy attribution; 10 release/smoke/pins readiness.

## Next steps in order
1. PR#28 CI: green->merge ah2-r13int->main SSH; red->browser exact failures, fix branch, re-watch.
2. Integrate r14 as 4.1-97/137 branch ah2-r14int, PR, CI, merge. Launch r15 exactly10 immediately (continuous).
3. Release latest merged (96/97): dispatch androidharness2-build.yml main via browser defaults publish_release, download artifact, verify SHA vs release, arm64, size (~52MB legacy packaging), save ~/workspace/your_files/AndroidHarness2-4.1-NN-arm64-v8a.apk attach in chat. Flag legacy-packaging tradeoff + MCP OAuth re-auth + LangSearch free key.
4. dependency-pins.yml dispatch on main post-96, review 4 pin files non-empty, commit together PR+CI STRICT. device-smoke.yml dispatch once.
5. Update ~/MEMORY.md AH2 line each ship.

## Device evidence / open issues
- Cache: 95.91% headline; msg223/93 history mutation (fixed 94); 872,609 cold 846min keepalive 10h cap (fixed 96 wall30h); adoption 616->59 compact+update expected.
- User asks queued in r14: auto-scroll to bottom, copy times/durations, shell syntax break (study-guard inline comment; recovered, Yandex works, x.com SNI substring matched yandex.com — removed).
- Residuals: device verification R8/legacy packaging/intent_handlers/queue badge; GPU publish token unset user-side; subagent burst thresholds; LangSearch free key user-side.
- Meta cache: automatic prefix, prompt_cache_key routing, retention 24h hint not guarantee, ember-1.1 $0.07/$0.002/$0.35 per1M. Mojeek NOT keyless. Tavily/Marginalia/Exa keyless verified.

## For the next Muse
Read this file + ~/MEMORY.md + ~/memory/topics/androidharness2.md first. You inherit: PR#28 CI, round14 builders, release owed. Do not redo merged rounds. Keep exactly10 builders, SSH merges, signed APK delivery in AH2 chat, cache-hit priority. Verify every claim; CI is gate; no debug builds.

## Currently working on (2026-12-24 14:30 CST, if cut off)
- PR #28 4.1-96 CI running (watcher proc_5572d5c96c38). PR #29 this summary CI running.
- Round14 DONE exactly10, patches r14-1..10 ready integrate 4.1-97 after 96 merges: auto-scroll pin, copy timestamps, sh-n guard, bg wait cap90s, QuestionCard vanilla, Tavily keyless trio, fieldOrder, keepalive extension tranche, legacy attribution null, pins first-dispatch fix.
- Then: merge 96, integrate97 PR CI merge, launch r15 exactly10, release latest signed APK in chat, dispatch dependency-pins + device-smoke.

## Standing instruction (2026-12-24 14:51 CST)
Update this summary after each update (merge, PR, round, release, user request) and push to GitHub main CONTINUATION-2026-12-24.md.
Latest: 4.1-96 merged c793163a, summary merged 1710f5a1, PR#30 4.1-97 CI running, round15 exactly10 launched.

## Update 2026-12-24 evening (91 shipped)
- User renumber exception: next APK after 90 is 4.1-91 versionCode131, consolidating rounds 8-14 (formerly 91-97). Main head d399f4cdc2cb, release run 51689209104 success, GitHub Release v4.1-91 asset AndroidHarness2-4.1-91-arm64-v8a.apk 51,971,559B SHA256 0af4e31eb9e6ebe84d73eddb583d42fa5c513f17b03dd66ecf83254936f3ed56, signer ade62a (CI gate), package com.androidharness.app2, arm64-v8a only, installs over 90.
- Cache: cold adoption removed (restart/idle/routing never adopt), fold preserves exact frozen system+tool list/order/schemas (history summary only), keepalive overdue foreground recovery due now, Nemotron no-cache-support expected excluded denominator, healthy append >=90% tail distance<=32 omitted deep still flags.
- Copy: Only-fails scope, timestamps/durations, selected chips filled/bordered, preview padding, count above Share/Copy, whole-turn Plain/Markdown/XML exact preview share-file over cap.
- Search: Exa/Tavily/Brave order, LangSearch spillover, Marginalia niche last, relevance gate majority, RRF/BM25 fusion, deterministic query expansion. Searched-web expand preserves scroll anchor.
- UI automation last resort hierarchy encoded; guard card informational not Failed; Thoughts duration excludes idle user timestamp.
- Running notification: agent_runs_v2 IMPORTANCE_DEFAULT, PRIORITY_DEFAULT, FOREGROUND_SERVICE_IMMEDIATE.
- Planner/verifier expectation-observation tail, replan mismatch, self-consistency hard tasks.
- JADX digest mandatory. R8 dontwarn optional deps.
- Residuals/device owed: install over 90, restart Request1, fold exact, keepalive overdue ping, Nemotron label, healthy append, copy sheet/Only-fails, searched-web scroll, search relevance, guard card, Thoughts duration, running notification shade Samsung, ask_user, backup, Yandex, JADX, loop. GPU publish token unset, LangSearch free key user-side, MCP OAuth re-auth, legacy packaging tradeoff, dependency-pins/device-smoke dispatch.

## Update 2026-12-24 late (4.1-92 shipped)
- 4.1-92 versionCode132 shipped, run 51691647126 success, head e670b54f, release v4.1-92, APK 51971559 bytes SHA256 12183d604dbb98eb5c3f79478e4db66533d4c6e9421ab3e3f9dccb4d4787ba05, signer ade62a2a installs over 91.
- Root cause running notification: first policy emission before activity visible consumed one-shot startPersistent, service never started. Fix visible transition retry, re-assert startForeground, promote before stop, silent agent_runs_v2, delete legacy agent_runs. Exactly10 builders.
- Device owed: install over 91, cold start shade ongoing notice, active run background shade/Now Bar, Stop action.

## 4.1-93 shipped Dec 24, 2026
- versionCode 133, head 8cb3a580, CI run 51699172319 success, release v4.1-93.
- APK AndroidHarness2-4.1-93-arm64-v8a.apk, 51,975,655 bytes, SHA-256 bd4b54f5f4d2e5e5e9a80ebd1119ec5e11a1c9f821c36bfdd7b506754911b9f5, signer ade62a2a continuity verified by CI gate, installs over 4.1-92.
- Root cause: ba8f8f46 gated FGS start on keepAlive. Fixed decoupling, channel agent_runs_v3 IMPORTANCE_HIGH silent, Samsung automation extra only, style absent, promoted diagnostic log debounced status simpleName only.
- Copy sheet grouped Scope/Format, larger line-snapped preview, Plain/Markdown no thoughts/tools, XML full, Only fails retained.
- Device owed: install over 92, shade idle/active, Now Bar/lockscreen, copy large font and formats, cache restart/fold.
- Note internal rounds once used 93 to 97, shipped 4.1-93/133 is different.

## 4.1-94 shipped Dec 24, 2026
- versionCode 134, head 0f5b9a1a, CI run 51703297861 success, release v4.1-94.
- APK AndroidHarness2-4.1-94-arm64-v8a.apk, 51,975,655 bytes, SHA-256 b00df3552e202fffc200e40b4b9c99d4797a7f5facd826d94c0a204cc784984f, signer ade62a2a continuity CI gate, installs over 4.1-93.
- Notification: promotion gated on canPostPromotedNotifications (Samsung builds that cannot post promoted keep plain ongoing shade card), singleton group agent_running against Android 16 autogroup burial, diagnostic log adds areNotificationsEnabled/channel/automation/nowBarGate/group/alerts/live.
- Cache: keepalive fairness aging (overdue queued 0-ping chats enter coverage ahead of larger), queuedSince persisted, queued diagnostics age/count, queued never coveredNow. Pending tool schemas frozen out of existing chats, never adopted at compact, diagnostic toolSchemaFrozenPending, Adopt at compact button removed.
- Copy: compact grouped Scope/Format grid chips, sheet drag disabled, fixed header/footer, preview fills space with bottom padding, count cannot overlap last line.
- Device owed: install over 93, shade idle/active, Now Bar/lockscreen, promoted log line values, copy grid screenshot/scroll, keepalive queued ping, pending-9 wording.

## Update 2026-12-25 (4.1-98 to 4.1-101)

- 4.1-98 (versionCode 138) superseded the v4.1-97 release published before the final compaction diagnostic landed; there is no separate 4.1-97 heading in CHANGELOG.md, its contents are recorded under 4.1-98. Contents: projected-cold send auto-decided by expected cost over an 8-turn horizon instead of the cold-cache dialog, shell and verification fixes including cleanup verified 33/33 clearing a false verification recheck, one IME inset owner, and keepalive due execution (future pings unmetered, due-at-enqueue connected, one metered fallback 30 minutes after due time, duplicate due guard).
- 4.1-99 (versionCode 139): keyboard launch fixed by returning MainActivity to `adjustResize` with Compose `imePadding()` as the single IME displacement owner, glass chat bottom reserve removed, question card compact scale (16sp title, 48dp options/send, 32dp badge, vanilla structure and colors), `memory_search` empty result is success, expanded composer editor no longer double-counts navigation-bar padding.
- 4.1-100 (versionCode 140), base head 9abfe395: gap closers, see GAP-CLOSERS-4.1-100.md. Exit honesty, deterministic verification, structured errors anti-thrash, keepalive exact-prefix store 3 to 8 chats with 24MB total cap, notification snooze diagnostics, device forensics provenance, named regression gates in release, PR, and nightly workflows. The deferred list in that file is the accurate deferred list.
- 4.1-101 shipped Dec 25, 2026 (versionCode 141, head faba1aab, installs over 4.1-100): verifier false recheck fix on top of the 4.1-100 verification semantics, gap closers carried forward unchanged, deferred list unchanged, docs and release audit (README badge was stale at 4.1-98, FEATURES at 4.1-100 with stale 3-chat keepalive and unmetered-only wording, this summary ended at 4.1-94). The earlier in-flight wording for 4.1-101 is superseded by this shipped state; device proof below is still owed.
- Device proof still owed from GAP-CLOSERS-4.1-100.md: keyboard, question scale, notification snooze readback on the snoozed device, cache keepalive coverage, breaker behavior on real repeated failures, plus the 4.1-101 false recheck case. CI green is not device proof.
- Round15 patches r15-1..10 ready locally base ah2-r14int; reconcile vs main 4.1-101 before integrating, do not blind-apply. PR#30 merged; copy timestamp fix in main.

## Update 2026-12-25 (4.1-102 in flight)

- 4.1-102 (versionCode 142) in flight Dec 25, 2026: max-cache keepalive HTTP 400 fix is the release theme, on top of shipped 4.1-101. Release prep (builder 10) bumps app/build.gradle.kts to 4.1-102 / versionCode 142 and updates the README badge (4.1--102), CHANGELOG head (## 4.1-102 (versionCode 142), the exact shape .github/scripts/version-guard.sh requires), FEATURES version line, this summary, and the GAP-CLOSERS-4.1-100.md status paragraph (deferred list unchanged, nothing promoted by 4.1-102).
- Release route verified in .github/workflows/androidharness2-build.yml: workflow_dispatch only, publish job gated on publish_release=true and refs/heads/main, signer gate ade62a2a, arm64-v8a-only gate, artifact AndroidHarness2-4.1-102-arm64-v8a.apk. No 4.1-102 CI, release, hash, or device result is recorded yet; coordinator owns integration, dispatch, release, and signed APK delivery.
- Device tests owed for 4.1-102: install over 4.1-101; keepalive ping completes without HTTP 400; following request shows the expected max-cache / exact-prefix hit after idle, cold restart, and app update (Request 1 hit, no exactPrefixUnavailable regression). Prior owed proof still stands: keyboard, question scale, notification snooze readback on the snoozed device, cache keepalive coverage, breaker behavior on real repeated failures, and the 4.1-101 false recheck case. CI green is not device proof.

## Update 2026-12-25 evening (4.1-103 round, 10 builders)

- 4.1-102 landed and released (v4.1-102). Dec 24 snapshot PR/watcher/round numbers remain superseded; do not act on them.
- 4.1-103 (versionCode 143) notification 9101 spam fix is on remote main at 91ae39b (9 files): static determinate red Segment(100) instead of indeterminate ProgressStyle, canPostPromotedNotifications gate, dedupe/throttle all collectors with elapsedRealtime, watchdog cancel/repost and idle polling removed, diagnostics state kept. Option B full bar can look done; Option A BigText-only is the immediate fallback if it reads as complete or 60s logcat still logs progressSegments on the S25 Ultra. This supersedes the 4.1-96 OG indeterminate restoration for this round by owner authorization.
- Chat scroll-reset fix integrated locally under the same 4.1-103 before any 103 APK was built or released (no 104 bump needed): ON_START no longer scrolls, list index/pixel offset preserved across app switches, pinned follow/jump scrolls by exact delta to true bottom. Cause was ChatScreen ON_START scrollToEnd -> scrollToItem(last) top-aligning a tall last item, corrective snap reading pre-jump layout.
- Push route correction: the 91ae39b push went through a connector approval card, against the standing rule. Owner permanently revoked the SSH-only / never-connector-writes rule on 2026-12-25 19:51 CST ("Fuck that rule. Do whatever is easier for you"), after authorizing connector access at 19:50 CST. Use the easiest authorized route for push/merge/PR/dispatch; the old SSH-only rule is dead and must not be reimposed. SSH route in this VM: ~/.ssh/config was missing; a proxy CONNECT route to ssh.github.com:443 now reaches GitHub SSH, but the VM id_ed25519 public key is not authorized on the GitHub account (Permission denied publickey), so SSH push/merge and workflow dispatch must go through the signed-in browser or an authorized key. Signed APK only, never debug, name AndroidHarness2-4.1-103-arm64-v8a.apk, signer ade62a2a, CI is compile/test gate (no local JDK).
- Snooze clearing owed on device after installing fixed build: get uid from pm list packages -U com.androidharness.app2, exact key from cmd notification snoozed (snoozed 9101 may not appear in cmd notification list), then adb shell "cmd notification unsnooze '0|com.androidharness.app2|9101|null|<uid>'", idle/active dumpsys, 60s logcat progressSegments count. CI green is not device proof.
- Cache top priority (Muse Ember 1.1): 103 diff touches no prompt-cache identity, prefix, frozen schemas/tools, keepalive, routing or labels. Diagnostic was an idle/retention cold start, not a prefix identity break: request 1 cold after update plus 407 idle minutes, identity same, request 2 hit 96.6%. Keepalive telemetry: probe at about 23m idle hit 0%, repopulated, then stopped, return paid a second miss. Break-even incremental is 34 warm pings plus warm return vs 1 cold return, about 8.5h at 15m spacing; 35x is the price ratio only ($0.07/$0.002 per 1M). No published 22m TTL; that was one observation, not a universal cliff. Keepalive interval/cap/stop redesign is audited as top-priority follow-up, deliberately not rushed into 103: changing the 25m constant alone is a no-op against settings floor and probe ladder, and a 1-2h coverage cap would cut proven overnight savings.
- Worldbook audit: appending entries.json mid-chat does not mutate the live prefix. Worldbook system text is a volatile FrozenSystemCache input, blanked in the non-volatile key and deferred mid-session (pinned bytes served); dynamic entries ride the volatile tail and always-active ephemeral insertions are pinned to first-served text. Adoption happens at compaction fold or non-volatile rebuild, by design. Permanent memory/rule saves must never mutate the live system prompt mid-chat; queue for new chats or ephemeral tail. Confirm system=same plus cached_tokens/hit ratio on next diagnostic.
- Install-time cache advice: install and return to the same chat promptly so keepalive re-arms while the prefix is warm; a new chat picks up pending tool schemas and can cold-start on tools identity. Version bump/install itself changes no wire identity.
- Audit corrections: ProgressStyle may render a white end dot (removing tracker icons does not remove it); device screenshot decides, Option A BigText-only fallback ready. Colorized promotion requirement is version-conflicted in official sources (guide must-not vs AOSP main requires); builder sets no setColorized, verify FLAG_PROMOTED_ONGOING on device, do not blindly add/remove. mIsPromotion is unproven Samsung-specific, do not gate on it. Segment red is contrast-sanitized, exact rendered red not guaranteed.

## Update 2026-12-25 night (4.1-104 round, 10 builders)

- 4.1-104 (versionCode 144) in flight Dec 25, 2026, on top of 4.1-103. Cache is top priority (Muse Ember 1.1); do not make changes that reduce prompt-cache hits, break cache identity/prefix stability, or disturb keepalive/cache behavior for a lesser fix, and permanent memory/rule saves never mutate the live system prompt mid-chat (queue for new chats or ephemeral tail). Final keepalive semantics: auto cadence is fixed dense 15m through the first 120 idle minutes, then ladder 20/25/30/45/60/90/120 evidence-capped with a 5m evidence floor (below a 6m ceiling, ceiling-1). No 22m TTL is claimed; the roughly 23m 0% probe was one observation, not a universal cliff. Nominal no-evidence full-hit coverage: 16th ping at 630m, not overnight and not 1,570m.
- First eviction (below 95%) in an idle period repopulates and protects: max 8 pings within 2h, one repopulation per idle period, second eviction stops, protection exhausted stops awaiting the next main turn. Forward budget only (sunk repopulation excluded via baseline; next ping reserves cached price, last cost capped at the 95%-hit price). Fractions of cold-miss extra: 0.25 dense (idle under 120m; 0.40 from exactly 120m), 0.40 early (up to 240m), 0.50 base, 0.60 proven overnight only (idle at least 420m, spacing at most 45m, streak at least 8, proven at or past spacing, no ceiling at or below proven); $0.05/chat absolute cap still binds. Pre-fire likely-cold gate skips for $0 and preserves the prefix (past learned ceiling after repopulation used; after update past max(proven, 15m); past max(proven, spacing) + 30m with fewer than 4 affordable protection pings).
- Settings/network/legacy/telemetry: default 15m, stored legacy 25 auto-migrates to 15 once, chosen sparse 30m or more kept exact. Metered fallback due+5 at dense/protect spacing (45m or less), due+30 at wider ladder spacing; due ping may use any connected network, future pings prefer unmetered. Legacy repopulate-stop record re-arms once after update only if at most 2h since the repopulate ping, entering protection; older stays stopped. Telemetry/diagnostics fields: phase (dense/ladder/protect), scheduledGapMin, actualGapMin, repopulated, repopulations, forwardSpentUsd, capFraction.
- Tool freeze frozen out for this chat: pending schema set/content changes do not adopt at compaction fold, gone tool is a stub at its frozen index, new non-core tools load tail-only via deferred index, only a new chat gets the current set (exceptions: deferral off, unknown-format fold adoption, first/empty snapshot). Scroll polish: jump-to-latest wait re-checks shouldScroll() each frame so a user grab exits early; snap guard unchanged, position preserved, scrolled-up readers never yanked.
- Notification 9101 device verdict: Option B FAILED on device: on 4.1-103, after unsnoozing 9101, a 60-second active-shade logcat counted 851 progressSegments lines (14.18/s), so the static determinate segment still spams SystemUI. Option A BigText-only is therefore implemented in 4.1-104, not pending: zero progress style, segments, or progress extras in either branch, idle explicitly setRequestPromotedOngoing(false) with no short critical text, and an active-to-idle transition forces an immediate repost so a promoted card cannot linger idle. Idle readback on 4.1-103 also showed PROMOTED_ONGOING plus progressSegments x1 while mIsPromotion=false despite the Now Bar chip; that audit finding is what the explicit idle setRequestPromotedOngoing(false) and forced repost fix, and nothing gates on mIsPromotion. 9101 must not be re-snoozed. Device retest is owed after installing 4.1-104 (idle/active dumpsys and 60-second logcat expecting zero progressSegments); until then Option A is implemented, not device-proven.
- SSH Muse2 works: GitHub SSH push/merge via the Muse2 key is verified working, superseding the 103-round note that this VM's id_ed25519 was unauthorized (Permission denied publickey). Easiest authorized route still applies; the old SSH-only/never-connector rule stays dead.
- Docs now name 4.1-104 / versionCode 144 across CHANGELOG.md (head ## 4.1-104 (versionCode 144), exact version-guard shape), README.md (badge 4.1--104), FEATURES.md, this file, GAP-CLOSERS-4.1-100.md status (deferred list unchanged, nothing promoted), and HANDOFF.md.
- Device proof owed: install over 103 on the S25 Ultra, return to same chat promptly, dense hits over first 120 idle minutes, first-eviction protection and second-eviction stop, pre-fire $0 skip, metered due+5/+30, stored-25 migration and sparse 30+ exact, legacy re-arm within 2h only, telemetry fields, scroll grab, frozen-out schemas across fold, notification 9101 Option A retest after install (do not re-snooze; dumpsys/60s logcat expecting zero progressSegments and idle not PROMOTED_ONGOING; mIsPromotion=false despite Now Bar chip, never gate on it). CI green is not device proof. Signed APK only, never debug, name AndroidHarness2-4.1-104-arm64-v8a.apk, signer ade62a2a.
- Build #346 test job failed 1/4757: RunLoopHelpersTest.usageKnownRatioWithinToleranceSkipsPersistAndStallDetailJoins still fed legacy "identity same" after stallIdentity became exact-field parsing, so it read unknown instead of same. Fixture now uses the production-shaped identity summary. Guard: never suggest re-snoozing 9101; Option A BigText-only is already implemented in 4.1-104, and snoozing is only a workaround, never the fix.

## Update 2026-12-25 late (4.1-105 round, 10 builders)

- 4.1-105 (versionCode 145) local WIP on 900608f8; do not push until parent confirms redispatched 4.1-104 green. Build #346 failed 1/4757 stallIdentity fixture; fix pushed, redispatch pending; 104 not green/released/device-proven.
- Cache: named param-anchored strip evidence (bare mentions never strip), keepaliveShape2 wire tokens, Anthropic max strip only when safety user id sent, no-retention dense 15m whole idle with .25->.50 budget and noRetention telemetry. Pings params-parity, not thinking-off. Evidence floor 5m.
- Worldbook baseline manifest + mixed always/dynamic split; missing/failed load pins nothing; baseline pin eviction-exempt; additions tail, removals re-emit pinned anchored in order. Operit vs native path still device check.
- Shell per-stage verification + silent masked trivial-final note + diff/test/pidof informational attribution; ffmpeg/ffprobe missing preflight/pkg_install guidance, never claim video analyzed without frames, no native extractor claimed. Shell description unchanged.
- Notification ShadeVisibility read-only, never suggest re-snoozing 9101, Option A since 104 not device-proven. Attach label Photo in all locales.
- Device proof owed after installing 105 on S25 Ultra; CI green is not device proof.


## 4.1-106 update (2026-12-25)

Operit zero-cache-penalty borrowings only: hidden-reasoning pure-thinking guard, self-correcting tool errors inside tool results, verification evidence IDs. No XML tools, no mid-chat schema injection, no system prompt/tool schema/description/order changes. Cache maximization remains top priority. Device proof owed; keep 9101 unsnoozed.


## 4.1-107 update + seamless continuation (2026-12-25 late, America/Chicago)

READ THIS FIRST if you are a fresh Muse taking over. Owner device: Galaxy
S25 Ultra (SM-S938U), One UI, package com.androidharness.app2, repo
abdelnasser-tech/AndroidHarness2. Work with exactly 10 builders continuous
per round. Cache is TOP PRIORITY, always: maximizing cache in
AndroidHarness2 with Muse Ember 1.1 outranks every other fix. Never reduce
prompt-cache hits, break cache identity/prefix stability, or disturb
keepalive/cache behavior for a lesser fix. Permanent memory/rule saves must
never mutate the live system prompt mid-chat; queue for new chats or use the
ephemeral tail. UI/notification/shell fixes must not touch prompt building,
system prompt, tools, tool schemas/descriptions/order, routing, worldbook
rendering, or cache paths unless explicitly audited cache work. Shell tool
description is prefix material: do not edit it to explain parsing.

### Delivery rules (owner, hard)
- Signed APK only, never debug, arm64-v8a only, version bump every build,
  name AndroidHarness2-4.1-NN-arm64-v8a.apk, signer gate
  ade62a2a5fb32585a4bbe2642c3c0aa79d6910e7a49e9d57bef5cfe0bf05aa25.
- Deliver the APK in chat as an attachment whose filename AND alt text end
  exactly in .apk (alt text became the downloaded filename once and dropped
  the extension; owner was explicit: file ends in .apk).
- CI green is never device proof. No local JDK; CI is compile/test gate.
- Easiest authorized route for push/merge/dispatch (old SSH-only rule dead).
  SSH works via the owner's "Muse 2" key:
  GIT_SSH_COMMAND='ssh -F /home/hatch/.ssh/config -i /home/hatch/.ssh/id_ed25519 -o IdentitiesOnly=yes' git push origin main
  from ~/workspace/ah2-104/repo.
- Workflow dispatch/logs: gh CLI with a GitHub token the owner supplied in
  chat (value deliberately NOT recorded here or anywhere in repo/memory;
  rotate/vault it). No browser needed for dispatch/logs anymore:
  gh workflow run androidharness2-build.yml -R abdelnasser-tech/AndroidHarness2 --ref main -f publish_release=true
  then gh run watch <id> --exit-status. Browser only if gh route dies.
- Update this continuation after each merge/release/round and push to main.

### Notification 9101 saga (do not regress)
- Desired: 9101 unsnoozed and visible in shade whenever AgentService runs
  incl. idle; promoted pill/Now Bar only during active runs; keep red
  accent/numbers; no white progress circle; zero SystemUI spam.
  NEVER re-snooze 9101. Snoozing is a workaround, never the fix. Unsnooze
  once only by exact key from dumpsys if listed snoozed
  (was 0|com.androidharness.app2|9101|null|10391).
- 4.1-103 Option B (static determinate red ProgressStyle segment, canPost
  gate, dedupe/throttle, watchdog churn removal) FAILED on device:
  unsnoozed 60s active logcat = 851 progressSegments lines (14.18/s),
  later 151/10s and 173/15s. Smoking gun: AndroidX ProgressStyle writes
  android.progressSegments as java.util.ArrayList; Samsung One UI SystemUI
  expects Parcelable[], logs "Key android.progressSegments expected
  Parcelable[] but value was a java.util.ArrayList. The default value
  <null> was returned." on every bind and discards segments. Any
  ProgressStyle spams; static vs indeterminate only changes rate.
- 4.1-104 Option A: BigText-only both branches, zero ProgressStyle/
  segments/progress extras, promoted+shortCriticalText active-only, idle
  setRequestPromotedOngoing(false), forced repost active->idle, dedupe/
  throttle/canPost kept. mIsPromotion=false despite Now Bar chip; never
  gate on it. Red squiggly may be traded away; device screenshot decides.
- 105: ShadeHeal -> read-only ShadeVisibility, source-scan no-snooze guard,
  never suggest re-snoozing in diagnostics.

### Releases 103-107 (hashes/builds; verify before repeating)
- 103 vc143 bd520aa, build #344 run 51880515762 success, APK 52,004,327 B
  sha256 f6dae69c100d30d7030f0e1f05c465dcaefeb01d641392adbc4502cee88f9c4c,
  delivered+installed, Option B device-failed (above).
- 104 vc144: core 501a26f, urgent 9cfff0b, build #346 run 51884432734
  FAILED test 1/4757 (stallIdentity fixture), fix 900608f8, redispatched
  run 51886641888 SUCCESS all jobs, release v4.1-104, APK 52,016,615 B
  sha256 3a54ec9c5429166880d9b95474961b822c7944223fbddd019f97e7c74c338d7f,
  arm64-only, signer gate passed, delivered.
- 105 vc145: 1505b06 -> compile fix 455d90c0 -> regex/mutation fix
  b20a08dd, run 51889978479 SUCCESS, APK 52,020,711 B
  sha256 19b59cc97d71c1b5a5fc38b5a591a6e5a663e736ebb971e95501f130da0f69f2,
  delivered. GPU warning persists: AH2_GPU_PUBLISH_TOKEN not set; GPU
  package not published to AH2-GPU-Runtime, in-app GPU download may 404 if
  native hash changed. Still needs owner token/secret decision.
- 106 vc146 1a50a4f1 Operit borrowings (below), signed run 51892795976
  dispatched via gh; parent was watching at handoff — confirm result,
  download/verify/deliver exact .apk before claiming.
- 107 vc147 this commit: Operit2 capability mode (below). Dispatch signed
  build, watch, fix CI with 10 builders if red, deliver exact .apk.

### Cache/keepalive state (104/105)
- Incident: 407m idle, probe at ~23m scored 0% (evicted ~22m observed, NOT
  a published TTL), repopulated $0.0291 then stopped, return paid cold
  again (~$0.058 total). Ember 1.1: cached $0.002/1M, input $0.07/1M (35x);
  break-even 34 warm pings. Hits since: 94.51/96.51/97.45/98.26/98.57%.
- 104: dense 15m through 120 idle min, ladder 20/25/30/45/60/90/120,
  evidence cap ceiling-5 floor 5 (ceiling-1 below 6), no
  repopulate-and-stop (first eviction protects <=8 pings/2h, second stops,
  forward budget excludes sunk repopulate, pre-fire $0 likely-cold gate),
  budget .25<120m/.40 120-240/.50/.60 proven-overnight, metered due+5
  dense / +30 wide, stored-25 migrates to 15, sparse >=30 exact opt-out,
  ping params parity (thinking/summary/custom replay main; only
  maxOutputTokens=16 differs), evidence-poison guard, Ember 1.1 alias gate,
  restart stops if exactOptions false, strip reads allowReprobe=false.
- 105: named param-anchored strip evidence (bare mentions never strip),
  wire-collision shape tokens, no-retention (cacheStrip>=1) dense 15m whole
  idle + separate budget/telemetry, worldbook wb-baseline|v1 manifest +
  mixed always/dynamic split (additions tail, removals re-emit pinned,
  anchored prefix never rewritten; gated-off/failed-load pins nothing).
- Diagnostics to watch on device: keepaliveIntervalMin=15, lastHit >=95%,
  phase/scheduledGapMin/actualGapMin/repopulated/forwardSpentUsd/
  capFraction/noRetention render; confirm Ember wire (Chat/Responses send
  prompt_cache_retention 24h; Anthropic/Messages never does); tool freeze:
  pending schemas frozen out for chat life, new chat gets current set.
- Worldbook [60] entry wb_msh0r77y_yppsbz was appended to
  .harness/skills/operit-import/plugins/com.operit.worldbook/entries.json,
  but native reads .harness/skills/worldbook/entries.json + fallbacks and
  no operit sync exists in source: STILL device-check which file wins /
  whether [60] is visible. If adding operit fallback: read-only last
  fallback only, never save into it, identical rendered bytes.

### Scroll, shell, verifier, UI
- Scroll: app-switch snapped to top of tall last message (video 3/3).
  Fixed 103: ON_START no scroll, preserve index+offset, pinned follow to
  true bottom; 104 JumpThenSnap re-checks shouldScroll() in loop.
  Device proof: bottom switch away/back 3x stays, scrolled-up preserved.
- Shell honesty 105: silent masked trivial final (false; echo ok /
  echo SHELL_DONE after crash) named + ok=false; per-stage verification
  (masked check never passes, mutation after check stales, echoed fraction
  never passes, read-only fail + later passes owes no recheck); ffmpeg/
  ffprobe missing -> preflight shutil.which + pkg_install guidance, never
  claim video analyzed without frames, NO native frame extractor yet;
  UnicodeDecodeError -> errors='replace' + cap/filter before decode.
  Residual spoofs: /bin/echo, env echo, pipe echo, heredoc, node --eval.
- Attach label "Photo or image" -> "Photo" all locales (105). Option kept.

### Operit / Operit2 borrowings and rejects
- Borrowed 106 (zero cache penalty): pure-thinking-only guard (hidden
  reasoning, bounded nudge, main+subagent), self-correcting tool errors
  inside tool results (colon/package/deferred suggestions, frozen universe
  only), verification evidence ev- IDs (not in prefix).
- Borrowed 107: ReadOnly/WorkspaceWrite/Full capability + plan filter as
  EXECUTION gating only (CapabilityGate in ToolExecutionGuard, settings
  default Full, agent may restrict itself, only user raises; Plan chip in
  composer). Schemas/prompt/order untouched.
- REJECTED, do not copy: XML tool calling, mid-chat use_package schema
  injection, Operit2 mutable PromptHookRegistry (plan/goal/worldbook hooks
  mutating system/tool/history) — all wreck Ember prefix cache.

### Device proof still owed (S25 Ultra, in order)
1. Install latest signed APK over previous, return promptly to same AH2
   chat (protect warm cache; avoid new chat, pending schemas change tools).
2. 9101 unsnoozed: idle visible non-promoted; active promoted Now Bar only,
   screenshot shade/Now Bar itself, red accent/numbers, no white dot;
   60s active logcat target 0 progressSegments / 0 Bundle cast warnings;
   after run still in shade, promotion gone, not snoozed.
3. Keepalive: dense hits 120m, settings 15/stored-25 migration, protect/
   second-stop if eviction, telemetry fields, Ember wire, worldbook file
   precedence + [60] visibility, system=same + hit>=90% after worldbook edit.
4. Scroll 3x switch, scrolled-up, pinned growth, grab during jump.
5. Photo label; capability modes (ReadOnly blocks write/shell with exact
   switch text, WorkspaceWrite allows edit blocks shell, Plan chip + block,
   Full legacy); shell masked/ffmpeg/unicode cases; Gallery jank retest
   (was 12.1% -> 4.5-5.6%, p50 18ms) after 9101 spam gone.
6. GPU publish token decision; rotate/vault the gh token.
