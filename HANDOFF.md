# AndroidHarness 2 handoff

Last updated: 2026-12-31 (America/Chicago). This file is the cold-continuation
record for AndroidHarness 2. It contains no secrets: no keys, tokens,
passwords, keystore material, or verification codes. Signing material lives
outside the repo in CI secrets and the owner's local storage; never commit it.

## Identity and delivery rules

- App: AndroidHarness 2, package `com.androidharness.app2`, label
  AndroidHarness 2, namespace `com.androidharness.app`, no `.debug` suffix.
- Repo: https://github.com/abdelnasser-tech/AndroidHarness2 (public).
  Upstream: https://github.com/Sanuu7/AndroidHarness.
- Native libraries: arm64-v8a only.
- Signer SHA-256 (public fingerprint, safe to record):
  `ade62a2a5fb32585a4bbe2642c3c0aa79d6910e7a49e9d57bef5cfe0bf05aa25`.
  Every delivered APK must verify this signer and install over the previous
  build. Never expect an uninstall to fix a signer mismatch.
- APK attachments keep the real filename ending in `.apk`, e.g.
  `AndroidHarness2-4.1-107-arm64-v8a.apk`.
- Deliver a verified signed APK immediately when the release workflow goes
  green. Never wait for a full builder round, never ship a requested item
  missing without flagging it, never deliver a partial or debug APK.
- Verify before claiming: remote head, run id and head, job conclusions,
  package, label, versionName/versionCode, arm64-v8a only, size, SHA-256
  against the release digest, signer, install-over. Label claims verified,
  inferred, or unproven. CI green is not device proof.
- Release workflow: `.github/workflows/androidharness2-build.yml`,
  workflow_dispatch only, `publish_release=true`, ref main. A push to main
  does not trigger a release. Tag format `v4.1-<n>`.
- This is the owner's own app and repo. Update it directly; do not stall on
  cloned-repo approval framing.
- Never use em dashes in replies or drafts.
- Background notifications are fully silent by the owner's choice. Deliver
  build results in chat when he is awake and asks or returns.
- During builder rounds: exactly the ordered number of builders (10 in the
  4.1-102 round), check in every 10 minutes, post results as they land.

## Standing product priorities

1. Maximum prompt cache is the top priority, above every feature. Cold cache
   must auto-choose the cheapest action without asking. Meta reasoning
   summary stays Detailed for main requests.
2. Existing chats keep the exact frozen tool list, order, and schemas across
   updates. Pending schema set/content changes stay frozen out for the
   life of the chat; a compaction fold does not adopt them and only a new
   chat starts from the current set (exceptions: deferral off,
   unknown-format snapshot folded to adopt, first/empty snapshot). A gone
   tool stays an execution-gated stub at its frozen index; new non-core
   tools load tail-only through the deferred index. Never rewrite early
   history, system snapshot, or tool bytes in a warm chat.
3. The original ask_user question card only gets made reliable, compact
   vanilla form, no redesign.
4. UI automation is last resort after direct tool, API, connector, MCP, or
   plugin routes.
5. Copy: Plain Text and Markdown never show thinking or tools; XML is the
   full-detail copy. Copy sheet stays grouped and organized.
6. Notification: OG form plus extra info. Channel `agent_runs`,
   IMPORTANCE_LOW, id 9101, title AndroidHarness, Stop action, ongoing
   service card, Option A BigText-only with zero progress style,
   segments, or progress extras, promoted only while active, red accent,
   no white circle, no group, no companion, no channel or id rotation,
   no Samsung automation extras. Option B (static segment) FAILED on
   device in 4.1-103: unsnoozed 60s active-shade logcat counted 851
   progressSegments lines (14.18/s). Option A is implemented in 4.1-104,
   not pending: idle explicitly setRequestPromotedOngoing(false),
   active-to-idle forced repost. Idle readback had PROMOTED_ONGOING plus
   progressSegments x1 with mIsPromotion=false despite the Now Bar chip;
   never gate on mIsPromotion. Do not re-snooze 9101; device retest
   after installing 4.1-104 is owed, so Option A is not device-proven yet.
7. Keyboard: Compose `imePadding()` is the single IME displacement owner,
   `adjustResize`, composer anchored, no double lift. Yandex suggestions
   and autocorrect must work in the composer; password fields skip shortcut
   expansion.
8. Screenshots alone are not automatically a build request. When the owner
   says an area is fixed or to forget it, stop that line immediately.

## Current release state

- 4.1-101 (versionCode 141) was the last delivered build before this round:
  head `faba1aab`, run `51756937726`, 51,975,655 bytes, SHA-256
  `e001b96c672cb4f5adb726bb0c7d3ebe969300f75d24dcffb6367eff094af53e`,
  release https://github.com/abdelnasser-tech/AndroidHarness2/releases/tag/v4.1-101
- 4.1-102 (versionCode 142) landed 2026-12-25: head
  `e8fcc42170f800a9a49ed37ad172f0e8006c7cc5`, run `51829783292`, all jobs
  success (test, assemble, gpu-publish, sign, gate, publish), 52,000,231
  bytes, SHA-256
  `d140e9e72a8da85234e696bff4b22b23c2474c0f27071a08e42dbc7e750d51ff`,
  release https://github.com/abdelnasser-tech/AndroidHarness2/releases/tag/v4.1-102
  Verified from the downloaded APK: package com.androidharness.app2, label
  AndroidHarness 2, versionName 4.1-102, versionCode 142, arm64-v8a only,
  SHA-256 matches the release digest, signer pinned digest verified in the
  CI sign job. Installs over 4.1-101 by signer and versionCode; device
  install and behavior proof still owed, see below.
- HANDOFF.md itself landed in commit
  `60c29810f2c6c932ade1a6c7391b05c0d022e152` and was read back from GitHub
  byte-identical (16,271 bytes at first landing). Keep updating it with
  every discovery.
- 4.1-104 (versionCode 144) is in flight on top of 4.1-103; do not claim
  it landed, released, or device-proven until verified. Final semantics:
  keepalive auto cadence fixed dense 15m through the first 120 idle
  minutes, then ladder 20/25/30/45/60/90/120 evidence-capped with a 10m
  floor (proven 0 under a learned ceiling gives 10); no 22m TTL claimed.
  Nominal 16th ping at 630m, not overnight/1,570m. First eviction
  repopulates and protects max 8 pings/2h, one repopulation per idle
  period, second eviction stops. Forward budget only (sunk repopulation
  excluded, reserve cached price) at 0.25 dense / 0.40 early / 0.50 base
  / 0.60 proven overnight only. Pre-fire likely-cold skip costs $0.
  Metered fallback due+5 dense/protect (spacing 45m or less), due+30
  wider ladder. Stored legacy 25 auto-migrates to 15; sparse 30m+ kept
  exact. Legacy repopulate-stop re-arms once after update only within
  2h of the repopulate ping. Telemetry: phase, scheduledGapMin,
  actualGapMin, repopulated, repopulations, forwardSpentUsd,
  capFraction. Tool schemas frozen out for the chat (stub/tail-only,
  fold does not adopt). Scroll jump wait re-checks shouldScroll() each
  frame. Notification 9101 Option B failed on device (851
  progressSegments/60s, 14.18/s); Option A BigText-only implemented in
  104 (zero progress extras, idle setRequestPromotedOngoing(false),
  active-to-idle forced repost), do not re-snooze, retest after install
  owed; mIsPromotion=false despite Now Bar chip, never gate on it.

### Why 4.1-102 exists: the 2026-12-25 cache report

Owner report 11:07 CST: headline partial 72.4 percent, 677,596 of 935,869
cached, 3 hits, 1 miss. Request 1: 0 of 230,204 cached after update
140 to 141 and 528 idle minutes. System, tools, history append (+3),
routingKey, strip, wire, endpoint, model, headers, safety, and keyIdentity
all same; retention sent; keepalive stopped, pings 0, priorStop truncated
`pingFailedNotRetriedHttp400ErrorCodeNullMessageM`, chats 0, coveredNow 0,
queued 0. Pending tool schemas said 9 frozen out but listed 8 names, ending
mid-name `shell,sh`.

### 4.1-102 changes (10 builders, integrated, plus same-day additions)

Keepalive HTTP 400, root cause and fix:

- Inferred root cause, not yet device-proven: the ping sent
  `max_output_tokens=1` under mandatory minimal reasoning (effort none is
  HTTP 400 on Ember) with a detailed reasoning summary, and the provider
  rejected it. The truncated provider message began with M, consistent with
  max-output validation. Ping and main share request builders; system,
  frozen tools, history, routing key, retention, safety identifier, and
  temperature were identical or fewer on the ping wire. No tool_choice,
  parallel_tool_calls, or metadata on either wire.
- Fix: ping output cap 1 to 16, ping reasoning summary AUTO, main Detailed
  untouched, prefix bytes, routing, retention, safety, tools, and tail
  message unchanged.
- Full sanitized provider error capture: type, code (including explicit
  code null), param, and message parsed from flat, nested, and gateway
  shapes, secrets and opaque ids redacted, stored untruncated, shown in
  diagnostics. Stop token example `pingFailedHttp400InvalidRequestError`.
- Bounded 400 fallback: HTTP 400 is a pre-processing rejection with no
  usage and no charge, so a corrected retry cannot double-bill; usage
  received vetoes retry. Max 2 fallbacks, non-prefix fields only
  (retention, prompt_cache_key, safety_identifier, metadata, reasoning
  summary, temperature, max-output raise, thinking-off step up). Never
  retry auth, quota, rate limit, billing, model-not-found, content policy,
  context overflow, or prefix params. Successful shape remembered per
  model, API, and base URL for 6 hours.
- Never terminally stop on one 400: ping failure schedules a bounded
  backoff retry (max 3, 5m, 10m, 20m, capped 30m, persisted, reset on
  success and foreground sweep). Provider, key, price, and eligibility
  stops are transient. Re-arm after update, foreground, and settings
  re-enable. A stale-duplicate classification bug that erased transient
  re-arm eligibility permanently is fixed; enqueue signatures record only
  after WorkManager accepts.
- Exact prefix persistence: bytes purge only on session deleted, history
  truncated, or policy block. Gate stops preserve routing identity,
  anchors, and coverage. Id-head rescue tolerates null-id synthetic
  messages. Update re-arm generalized, once per upgrade, legacy
  versionCode 0 counts as changed. Store bounded 8 chats, 24MB, eviction
  protects live registrations.
- Diagnostics: stop reason no longer truncated at 48 chars (512 allowed,
  secret-shaped values dropped whole). Pending schema count equals full
  names shown (up to 32) plus explicit remainder; identity bound drops
  whole fields, never mid-name. Legacy rows display the remainder.
- Regression gate `keepalive-400` in `scripts/regression_gates.py` with
  pinned methods in CacheUsageTest, CacheKeepaliveTest, and
  CacheDiagnosticsTest. The exact owner fixture is a unit test. Note: the
  real ninth pending schema name was cut by the old cap and is unknown;
  the fixture supplies a ninth name and must not be cited as the real one.

Same-day additions after the builder round, all in 4.1-102 because the
signed APK had not assembled when each arrived:

- Reply to a message: Reply in the your-message dialog and the assistant
  response menu, quoted-message chip above the composer with dismiss,
  quote capped at 2000 chars, composes into the new appended user message
  or queued/steered text only. Earlier history, frozen system, and tools
  never change. Quote-only sends work; a blocked send keeps the chip.
- Verifier false recheck: a check piped through a read-only filter
  (`gradlew test 2>&1 | tail -20`, quote-aware pipe split so
  `grep -E 'a|b'` stays one filter), a bash/sh -lc wrapped check, and an
  executed script printing a full verified fraction (11/11 passed) now
  count as verification evidence. Non-filter pipes (cat, tee, xargs) and
  echoed or catted fractions never count.
- web_fetch 404/410 recovery: canonical variants (www, scheme, trailing
  slash, index document, .html, amp), sitemap candidates (including child
  sitemaps), and a bounded site search are tried automatically. A readable
  candidate returns as the page read naming the substitution. Unrecoverable
  pages return structured not-found success listing tried variants and
  candidates, so the completed lookup owes no verifier recheck.
  Recovery reads never spend extraction budget.
- Running notification absent from shade: a snoozed 9101 stays hidden
  while the service runs and same-id reposts update the snoozed record
  (device evidence: 9101 snoozed until 2027-01-23). A bounded watchdog
  detects active-but-absent 9101, cancels and reposts the identical OG
  notification up to 3 times per active period, and records attempts,
  result, and foreground-service start errors in notification diagnostics
  with app, channel, and service state. User-blocked app or channel
  states are reported, not healed over.

### 4.1-102 CI history worth knowing

- Run 51820333781 head 26b45ec5 failed: syntax error, missing closing
  paren in merged CacheDiagnostics valueOk expression.
- Run 51820902775 head b3fbbc8f failed tests only (assemble green, sign
  skipped): 7 integration test-expectation failures, fixed in tests.
- Runs 51822094015 and 51822943919 were cancelled deliberately to fold in
  Reply and the verifier fix before signing.
- Run 51823298864 failed compile: Reply chip Close icon missing import.
- Run 51823721386 failed 1 test: naive pipe split broke grep alternation.
- Run 51824630743 tests passed, gate keepalive-400 failed on a pinned
  method name that did not match the merged test name.
- Run 51825692232 failed RegressionGatesTest pinning the same old name.
- Run 51826686014 was cancelled to fold in the notification shade heal.
- Run 51827206057 failed 4 tests: snooze source pin matched prose, 404
  structured success broke the old gone-page expectation, diagnostics
  report summary format changed, sitemap token order.
- Run 51828661467 failed 1 test: weak one-token sitemap candidate counted.
  Fixed with a relevance threshold (two shared tokens or exact last
  segment).
- Run 51829783292 head e8fcc421 succeeded and published v4.1-102.
- Lesson: when renaming or merging a test, update both
  `scripts/regression_gates.py` pins and `RegressionGatesTest` pins.

## Device proof still owed

4.1-104 proof is owed first: install over 4.1-103, dense-phase hits,
first-eviction protection/second-eviction stop, pre-fire $0 skip,
metered due+5/+30, stored-25 migration, sparse 30m+ exact, legacy
re-arm within 2h only, telemetry fields, scroll grab, frozen-out
schemas across a fold, and notification 9101 Option A retest after
install: idle/active dumpsys plus 60-second logcat expecting zero
progressSegments and idle not PROMOTED_ONGOING (do not re-snooze;
Option B already failed at 851 lines/60s; implemented, not yet
device-proven). Nothing in 4.1-102 is device-proven until the owner installs over 4.1-101
and reports. Priority order:

1. Keepalive ping succeeds without HTTP 400; Request 1 cache hit after
   idle, restart, and update; exact prefix retention; full error
   diagnostics if a ping still fails; pending schema names count.
2. Notification visible in shade during an active run, Now Bar red
   squiggly and numbers, no white circle, Stop action. If still absent,
   read Troubleshooting notification diagnostics: diagnostic enum, app
   allowed, channel importance and user-set flag, 9101 in active list,
   service running, shade visibility check result, start error.
3. Reply quote chip, send, queued/steered reply, dismiss, quote-only.
4. Verifier card after a failed shell followed by a piped check and by a
   script fraction: no false recheck, no red Work summary.
5. web_fetch on a moved page (variant or sitemap recovery) and on a truly
   gone page (structured not-found, no failure).
6. Earlier debt unless already reported: keyboard anchor and Yandex
   suggestions, compact vanilla question, queued steer file and image,
   copy sheet Plain/Markdown/XML organization, frozen tools unchanged in
   a long chat, Backup now and daily backup, ask_user tap, loop trace
   replay, search relevance, warm cache repeated samples (one good sample
   is not proof).

## Remaining fixes, prioritized

1. Device verdicts above. Any keepalive failure: read the full captured
   provider error first, fix the named field, never guess.
2. CachePrefixLogger.prepare identity still reflects the initial strip on
   fallback success. Diagnostics only.
3. Named stream_options or include_usage rejection has no drop switch and
   stops as unknownParam. Add a drop switch if a provider ever names it.
4. Remembered ping shape re-probes after the 6 hour TTL. Watch for a
   recurring 400 at that boundary.
5. Keepalive retry enqueue network policy: future nextPingAt means
   unmetered primary plus metered fallback at due+5m for dense/protect
   spacing (45m or less) and due+30m at wider ladder spacing, so a
   metered-only backoff retry waits accordingly. Decide CONNECTED versus
   current policy from device evidence.
6. GAP-CLOSERS-4.1-100.md deferred list remains deferred unless promoted:
   stage-status shell wrapper, full shell grammar, structured errors
   across process death, MCP/plugin error protocol fields, provider
   classifier unification and Retry-After, memory and deferred delta
   commits, keepalive Spark/Wonder spend authorization, warm compaction
   captured-tail truncation, NotificationListenerService true snooze
   expiry, whole-turn copy completeness manifest, device/emulator gates,
   provider debug provenance header, shell_background completion as
   verification, external-edit tree-hash, directory binding, gating MET
   on any FAILED check without a named checkCommand, turn-scoped
   total-send budget, cold-send repricing with summary model, notification
   id rotation, companion, cancel-repost/healing beyond the read-only shade-visibility check.
7. Repo hardening: secret scanning, Dependabot, branch protection,
   SHA-pin actions, redact operational detail in public continuation
   docs, prune stale branches.
8. GitHub account hygiene for the owner: 2FA enrollment deadline
   2027-02-03 00:00 UTC, enrollment unconfirmed at last record. Token
   rotation note from 2026-12-17 unresolved. No credential values here.

## Cache facts, verified from primary sources 2026-12-19 to 20

- Meta: `prompt_cache_key` on Responses and Chat at https://api.meta.ai/v1,
  caching automatic, prefix identity is the main lever, the key is a
  routing hint and does not create a hit, use a stable shared-prefix key.
  Retention schemas accept in_memory and 24h; retention is a hint, not a
  guarantee. Usage: Chat `usage.prompt_tokens_details.cached_tokens`,
  Responses `usage.input_tokens_details.cached_tokens`. No cache-write
  price listed. Unknowns: minimum prefix, increments, key length,
  overflow, TTL, cross-model sharing, isolation. Do not import OpenAI
  numbers as Meta facts.
- Anthropic Messages: unknown fields return 400, cache_control ephemeral
  5m, no prompt_cache_key, metadata.user_id carries the safety identifier.
  safety_identifier max 64 chars, can be required.
- Reasoning is private; raw chain is never readable externally. Effort
  none returns HTTP 400 on Wonder, Spark, and Ember. Max effort exists
  only on Wonder 1.0, Spark 1.3, Ember 1.1, and Ember 1.0.
- Pricing per 1M tokens at last check 2026-12-20: Spark 1.3/1.2/1.1 input
  $1.25, cached $0.15, output $4.25. Ember 1.1 input $0.07, cached
  $0.002, output $0.35. Wonder input $4.00, cached $0.20, output $20.00.
  Ember 1.0 is a tier trap; never suggest it when 1.1 exists.

## How to continue cold

1. Read this file, CHANGELOG.md head, CONTINUATION-2026-12-24.md, and
   GAP-CLOSERS-4.1-100.md.
2. Check remote main head and the latest release workflow run before
   acting. Verify, do not assume, whether 4.1-104 landed.
3. If a build is in CI, watch it and fix failures from job logs, root
   cause first. Deliver the signed APK immediately when green, with the
   verification list above.
4. Update this file at every discovery: new root cause, CI failure,
   device verdict, deferred item promoted or closed. Commit and push it
   with the work, read back the pushed file, and report the commit link.
5. Keep secrets out of the repo, this file, memory, and chat. Refer to
   credentials only by where they live, never by value.


## 2026-12-27 v4.1-121/122
- v4.1-121 commits f661c7c + 64d1609, Debug 52079079747, Release 52080672361, APK AndroidHarness2-4.1-121-arm64-v8a.apk 52,057,575 bytes SHA-256 d8894f9ec43190578bf4bb2a5abb5c62bb3154bf862627d39248824b2ea4a81b. Device proof Dec 27: cap abort worked, queued-retry loop and Restore wrap found.
- v4.1-122 versionCode 162 skip-to-fit backup under 100 MB, retry-loop fix, UI/secret/heredoc fixes. Final run/APK hashes added post-release. Device proof owed: install over 121, manual backup succeeds under 100 MB with skip summary, no queued retry, Restore one line.

- v4.1-122 final: head c38cbf4, Debug 52085847876 success, Release 52087756714 success, APK 52,065,767 bytes SHA-256 be9513b5a92d3241ba1fa4c42aa0d291cd51e322ebf67f22ec3e7abf46b36994, signer ade62a2a...aa25. Device proof owed.

## 2026-12-27 v4.1-129/130
- v4.1-129 d31ee1b7 (versionCode 169) superseded orphaned 6a6fc2e on main; Debug 52169795696 cancelled by concurrency, Debug 52170090165 FAILED compile: proc-glob path in block comment opened nested Kotlin comment, unclosed comment at ShellScriptSyntaxGuard.kt:1024. v129 never released, fixed in v130. ShellScriptSyntaxGuard 5 advisory checks, claimAuditNotes 5 ephemeral heuristics capped at 1 continuation, zero frozen-prefix edits.
- Two bugs confirmed in d31ee1b7 diff, fixed in v4.1-130 (versionCode 170): loadedSkillsLine listed enabled skills on iteration 1 only, now tracks actual skill_view loads from session history every iteration; stderrFooter==null in shellOk false-failed exit-0 expected No such file checks, now only Traceback/CANNOT LINK flip exit 0, footer kept.

## 2026-12-27 v4.1-130/131
- v4.1-130 head 6b3cdd57, Release 52172003241 success all jobs, APK AndroidHarness2-4.1-130-arm64-v8a.apk 52,090,343 bytes SHA-256 733aa5838e145a945c5dfcd8b129b5cde44cdc303c8b04b695ba79ada7825c03, arm64-v8a only. First release 52170578150 test-failed 11 ShellScriptSyntaxGuard tests (missing-check shape, trailing-& flock, pipeline grep -v exclusion), fixed in 6b3cdd57. Device proof owed, incl v128 Find counts 16=3+13 device-shown Dec 27.
- v4.1-131 versionCode 171: Match words whole-word only (gall/gallery_frames diverge from Contains), drawer Messages (N) label with 80 cap named (Gallery 5 exact, limit 80), Find 1 of 16 matches label, markdown stripped in sidebar/Find snippets.

## 2026-12-27 v4.1-131/132
- v4.1-131 head c4abd1b7, Release 52173252531 success, APK 52,090,343 bytes SHA-256 131492e407ca064f3b1f0929551c730cc12582a041512016c3a12b67d3c32983. Device Find counts 16=3+13, Tools 51, drawer Gallery 5 exact under limit 80.
- v4.1-132 versionCode 172: FlowRow chip wrap (Compose FlowRow proven pattern vs horizontalScroll clipping), FilterChip fixed leading-icon slot (null icon width jump), All renamed Chat, snippet hidden for visible bubbles (highlight-in-place pattern), device-incident sweep upgrades. Whole-word match uses letter/digit/underscore word chars, equivalent to regex \b with underscore as word char (cat_1 has no whole cat).

## 2026-12-27 v4.1-132/133
- v4.1-132 head 60f31345, Release 52174811999 success, APK 52,094,439 bytes SHA-256 349f59674c38f3884b283d0b41838696c2308392e2836c112b3ba1955ce2cedb.
- v4.1-133 versionCode 173: 9101 throttle 1s to 15s, activity repost 5s to 15s, dedupe unchanged, no progressSegments. Skill wifi verbatim-line and charger-online rules.

## 2026-12-27 v4.1-133/134
- v4.1-133 head 258f79ab, Release 52176117417 success, APK 52,094,439 bytes SHA-256 eadcd7803ac6a708b671d0c33d8d6cbd31e5f6ada8d892830e52f8f85a7ef869. Proof: OngoingActivity 595/60s 9.917/s vs 67 1.117/s, SystemUI CPU 0 both.
- v4.1-134 versionCode 174: stable chip shortText, Wireless ADB notify dedupe, wifi never-toggle/never-forget-connected skill rule.

## 2026-12-27 v4.1-134/135
- v4.1-134 head f7906d6c, Release 52177566126 success, APK 52,094,439 bytes SHA-256 b822eb1010869d8915ec0fc93525ead635420bbca5941163ba2022e517a7e280.
- v4.1-141 versionCode 181: capability fallback initial not FULL, AgentEngine initial READ_ONLY, NonCancellable cleanup joins, local_chat JNI nullptr guards sampler/FindClass/NewByteArray, ChatViewModel DB failure logging.
- v4.1-140 versionCode 180: HangWatchdog /proc scan throttled from 20Hz to baseline/10s/2s-near-limit/expiry, commandProgress reuses ticks, Code streaming paced 50ms reveal; recovery hint before persistence commit so sent=DB bytes, hygiene label min-size; adb_pairing malloc/NewByteArray guards; runCatchingSuspend migration; FTP LAN cleartext warning; silent catch logging.
- v4.1-139 versionCode 179: actions/cache v5 Node24, AGP legacy-flag warning suppressed (flags intentional, R8 fullMode OOM history), 115 redundant conversions removed, AutoMirrored icons, KTLC-288 explicit Unit. Stale 0-ahead branches deleted after verify; ah2-r14int (1 ahead) and ah2-pool-pollheartbeat (2 ahead) kept. Cache-safe, no frozen change.
- v4.1-138 versionCode 178: ln cleanup single invocation, AdbClient dataLength bounds, WirelessAdb cancellation/generation, AdbShell permit/write-after-close, pairing isInitialized, START_NOT_STICKY reply, pty nullptr, Traceback line-start anchor.
- v4.1-137 versionCode 177: ShellPolicy scratch roots derive from applicationId app2, PairingContext synchronized use-after-destroy guard, ShellTool foreground strict no silent fallback audit, denylist guardrail wording unlimited not sandbox cage.
- v4.1-136 versionCode 176: recognition service BIND_SPEECH_RECOGNITION_SERVICE guard, cache-state-v1.tsv excluded from all backup/transfer rules, runCatchingStartup rethrows CancellationException, AppContainer order pinned by extraction tests, Edge/editor/image-text/snippets managers lazy for cold start. Cache-safe, no frozen prefix change.
- v4.1-135 versionCode 175: About identity/capabilities, unlimited strength-first self-model in env_status. Caps audit: keep only provider hard rejection, model context/request size, Android platform, crash prevention; cache fold/hygiene, output spill, throttle and approval gates are policy, named honestly, never presented as capability limits.

- v4.1-167 versionCode 207 (2026-12-29, Gemini 5-bug spec, runtime only, zero frozen prompt/schema/order/routing change): (1) MissingPath recursive closest-match under nearest existing ancestor, depth 6, cap 2000 entries, noise dirs skipped, exact basename first then same prefix+slot then edit-distance, cap 10 plus omitted, spec wording, never auto-read. (2) Masked shell chain failure header "[chain failure] Stage k of n failed (preview), masked by final exit 0. Tool call marked failed; verification recheck queued." plus VerificationEvidence banner "Recheck needed: failed stage k/n (preview)"; is_error marking already existed via maskedChainFailure, expected diff/cmp/grep probes already excluded. (3) AutomationValidity tool-result gate: binder/keyevent failure inside loop-shaped shell command appends "[automation aborted] Attempt k of n failed (...). Remaining n-k attempts skipped. Prior launched status is not progress. Run verdict: INVALID." and marks result failed, wired in ShellTool and DeviceOwnerShellTool. Limit: AH2 does not own the agent loop executor, so it cannot stop remaining agent attempts itself, it marks the result INVALID so the loop must stop. (4) scripts/version-collision-check.sh plus publish_release workflow step before Gradle: refuses same versionName/versionCode on latest release or main at different SHA with spec wording, clean pass prints version check ok. (5) Acceptance validity gate in same detector: "Run verdict: INVALID (invalid/total attempts invalid; first failure attempt k: cause). Acceptance pending parse is blocked until a clean run completes with 0 invalid attempts." Limit: blocks the label in tool results, cannot rewrite model final text. Device proof owed: nested read_file miss, ls-fail chain, binder loop, version collision refusal.

## Queued minors from Gemini audit of 4.1-167, 2026-12-29, no rebuild alone
- AutomationValidity bare "appops" match needs error marker pairing, clean appops output can false-abort.
- version-collision-check.sh: compare versionCode against main independently, fail closed when gh absent or API empty.
- DeviceOwnerShellTool duplicate AutomationValidity.inspect call, dedupe.
- ExitCodeExplanation chainHeader only when likely != null, name stage otherwise too.
- FileTools singular exact-match wording when exact coexists with fuzzy.
Audit verdict: approved to install 4.1-167, zero blockers, zero frozen-surface changes. Device proof owed per audit list.

## 2026-12-30 v4.1-171
- Global keepalive ledger charges forward protection spend only (V2 ledger, seeds from records forward spend, V1 abandoned): first cold repopulation sunk premium excluded, hit pings still ration at $0.15/10h, one-repopulation policy unchanged. Diagnostics keepaliveGlobalSpentUsd/CapUsd/RetryMin. Minors: recoveredAfter target matching, post-final correction keywords, ModelsDev atomic move. Zero frozen change, no new settings.
- Device proof owed: idle return after other chats repopulated shows pings sent not global-cap starved, problem row global fields populated; unrelated shell success does not clear failed target shell.

## 2026-12-31 v4.1-172
- BoundedChoiceGuard: blank-line explanation paragraph inside a numbered option buffers and joins the option only when the next number continues the sequence (Dec 31 screenshot shape is the regression fixture); trailing Your own answer option dropped, card free-form covers it; your call is a question cue. Vanilla card unchanged.
- Minors: recoveredAfter/isVerification check-like needs command position, substring mentions do not recover; empty trigger targets only argument-less both sides. Ledger ring 512 to 4096. Cross-chat cold exposure rejected as a guard with numbers in CHANGELOG: pre-send cannot distinguish cold from hit, blocking costs the same cold main and loses protection. retryMin -1 after turn expected, left.
- device-incident skill: root-source one-pass protocol added (evidence before kill, route table, idiom search, CPU math, ask_user approval last; Dec 31 tr/zx.azenith fixture). On-demand skill only.
- Device proof owed: install over 171, numbered-options-with-explanation-paragraph shape cards tappably with recommended badge; echo test after failed shell does not clear verify-on-stop; idle keepalive pings not global-cap starved (171 carryover); next stray-process incident names root source in first pass.

## 2026-12-31 v4.1-173
- Large-prefix keepalive spacing budget-aware spreading: overnight tranche cap 45m ladder/proven (was dense 15m cliff at fraction 0.60), base cap 25m, dense 25m when proven survival >=25m, unproven stays 15m, evidence ceiling binds. Overnight fraction 0.65 marginal math in CHANGELOG. Fixture: proven-45 ping19 755m ping21 845m covering 756m; unproven does not cover.
- Minors: AskUser second-paragraph recheck, cat read-back verification, argument-less positive test, chain note exact final stage, pythonNullableNote variable non-null default exempt, previous_text specific recovery steer. Zero frozen/settings/wire.
- Device proof owed: install over 172, overnight large chat problem row shows interval 25/45 not 15 cliff and warm return; card shape still cards; previous_text recovery self-serves.
