# Deferred device router tool — design and verdict

Status: **design only, do not implement** (measured 2026-12-23, base `ah2-80-integrate` @ `209d808`).
No code, schema, prompt, or settings change accompanies this document.

## Question

Operit's device breadth (many small device tools) raises the idea of replacing
AndroidHarness2's individual device-tool schemas in the frozen prefix with one
deferred router tool, e.g. `device(action, args)`, to save prompt-cache cost.
Priorities: maximizing cache / saving money first (muse-ember-1.1: $0.002/1M
cached, $0.07/1M uncached, $0.35/1M output), cache prefix sacred, vanilla-simple.

## What "device tools" means here

Non-core tools that act on the phone/OS/apps rather than the workspace, code,
or web. Core device-ish tools (`env_status`, `shell`, `shell_background`,
`bg_list`, `bg_kill`, ~6,029 wire chars) are excluded: they are in
`DeferredTools.CODE_CORE`, used constantly, and routing them would tax every
chat. Browser tools are measured separately as a variant.

### Measured schema wire size

Method: source parse of each tool's `name` + `description` + `parametersSchema`
string literals, serialized-JSON structural overhead, plus the same 48-char
wrapper `ToolSchema.wireChars` uses (`llm/Llm.kt`). Validated against
`tool_search`, whose exact wire size is computable by hand: parser 792 chars
vs exact 752 (+5%). Treat all figures as ±5% estimates, not exact bytes.
Tokens use the codebase's own 4 chars/token approximation
(`DeferredTools`: 120,000 chars ≈ 30k tokens).

Code-section device set (15 tools, all non-core, all currently preloaded):

| tool | wire chars |
|---|---:|
| app_settings_change | 4,261 |
| app_plugins | 1,900 |
| automation_create | 1,703 |
| read_logcat | 1,275 |
| android_sdk_install | 996 |
| copy_protected_file | 886 |
| device_owner_shell | 861 |
| request_storage_access | 850 |
| app_settings_find | 798 |
| pkg_install | 728 |
| doctor | 668 |
| automation_manage | 372 |
| pkg_search | 318 |
| automation_list | 239 |
| pkg_list | 152 |
| **total** | **16,007 chars ≈ 4,002 tokens** |

Variants: Chat-section device set (`reminder_set/list/cancel`, `alarm_set`,
`timer_set`, `read_screen`) = 4,704 chars ≈ 1,176 tokens. Non-core browser
tools (14) = 7,153 chars ≈ 1,788 tokens. Whole parsed catalog (103 tools
across all sections, never all attached at once) = 82,915 chars.

## Current mechanics already solve most of this

`DeferredTools.splitLoaded` freezes the attached list at the first request:

- Catalog ≤96 deferrable tools and ≤120,000 wire chars: **everything preloads**
  plus `tool_search`. This is the normal regime today, so the 15 device
  schemas above sit in the frozen prefix and bill at the cached rate.
- Larger catalog (hundreds of MCP tools): core + `tool_search` only; every
  non-core tool — including all 15 device tools — is already deferred behind
  a one-line index entry (~85 chars each, ~1,275 chars for the set) and loads
  its schema through a `tool_search` result appended at the end of history,
  never rewriting the prefix. Loaded tools execute by exact name through the
  full registry with usual approvals.

So a router only saves anything in the preload regime, where the schemas it
removes bill at the *cached* rate. In the large-catalog regime the saving is
already captured by deferral, and a router would add a second indirection on
top of `tool_search`.

## Cost math (ember-1.1)

A minimal router schema (`device(action, args)` with the 15 actions named in
the description and a `describe` action for parameter schemas) measures
~803 wire chars. Net prefix saving in Code: 16,007 − 803 = **15,204 chars
≈ 3,801 tokens**.

- Cached, per request round: 3,801 × $0.002/1M = **$0.0000076/round**
  ($0.00076 per 100 rounds; same per keepalive ping).
- Cold miss / fold rebuild, once: 3,801 × $0.07/1M = **$0.00027**.
- Context window: 3,801 tokens is 0.38% of the 1M window; the fold threshold
  arrives that much earlier. Negligible.
- A chat that never touches a device tool saves cold + 50 rounds ≈ **$0.00065**
  total. That is the entire upside.

The downside is the extra round when a device tool *is* used. With free-form
`args`, the model does not know an action's parameters unless the router
description carries them (eroding the saving) or it first calls
`device(action="describe")` / `tool_search` and waits a round. One extra
round resends the whole cached prefix plus thinking/output:

| prefix size | extra round cost (cached resend + ~300 thinking tokens) |
|---:|---:|
| 50k tokens | ~$0.00021 |
| 200k tokens | ~$0.00051 |
| 400k tokens | ~$0.00091 |
| 900k tokens | ~$0.00191 |

Break-even at a 400k prefix: the router must save for **~84 rounds** in a chat
to repay **one** describe/load round. Device work is exactly the long-chat,
large-prefix case (study-guard, blocklist, diagnostics turns), so the
expected value is negative whenever a device tool is used, and ~$0.00065
positive when none is. This is the same arithmetic that made preload the
default in `DeferredTools` ("the index and the extra step cost more than the
schemas they save"), and device evidence there (82,164 → 16,244 cached tokens
after a deferred load in the old append-to-list shape) is why loads append at
the history tail.

Force-deferring just the device set through the existing `tool_search`
(index ~1,275 chars, net saving 14,732 chars ≈ 3,683 tokens) has identical
economics minus the new schema — it strictly dominates a router, and it is
still not worth it under the same break-even. Recommendation: **neither**.

## Risks a router would add

- **Approval granularity.** Approvals are keyed by inner tool identity
  everywhere: `isReadOnlyCall(args)`, `grantKeyFor(args)`, Plan-mode
  exceptions for `AppSettingsChangeTool`/`AppPluginsTool` type checks,
  always-confirmed reminder/alarm/timer and automation cards, pkg/android-sdk
  approval in every mode except Full access, approval previews, remembered
  grants. A router that presents as one tool name must re-dispatch all of
  these by action before any approval decision, or a remembered grant for
  `device` silently pre-approves `device_owner_shell`. That is a large,
  security-sensitive surface to save $0.00065/chat.
- **Discoverability.** Deferred `search_chats` already produced guessed
  wrong-tool names and non-invocation on device (Dec 22, 2026, noted in
  `DeferredTools.CODE_CORE`); `tool_search` needed synonyms/stemming/alias
  resolution to fix "chat history" missing `search_chats`. A router hides
  names one level deeper and invites malformed `args` for the biggest schemas
  (`app_settings_change` alone is 4,261 chars of guidance).
- **History teaches the wrong shape.** Router calls in history teach
  free-form `args` guessing instead of exact tool names — the same failure
  mode as rich-object `ask_user` calls persisting after the vanilla restore.
- **Snapshot/fold churn.** Removing 15 attached schemas and adding one is a
  prefix change: clean only at fold/new chat via the existing pending-fold
  machinery, and every existing chat keeps the old list until then. The
  transition itself is handled, but it spends the one batched-rebuild slot
  for a negative expected saving.

## If this is ever implemented (spec, for the record)

Only with coordinator approval, batched into an already-planned prefix
rebuild, adopting in new chats/at fold:

1. `device(action, args)` where `action` is an enum of exact existing tool
   names; `args` validated against the inner tool's schema before approval.
2. Engine unwraps to the inner call **before** read-only classification,
   grant-key lookup, Plan-mode checks, approval preview/card, hang-guard
   binding, parallel-read exclusions, and UI rendering — the user always
   sees and approves the inner tool name, never "device".
3. No remembered grant may key on the router name.
4. `describe` returns the inner schema as a tail-appended tool result, like
   `tool_search`; loaded actions stay callable by exact inner name too.
5. Tests pin: grant isolation between actions, always-confirmed actions
   still confirm, Plan-mode exceptions unchanged, malformed args rejected
   pre-approval.

## Revisit triggers

Re-measure if any of these become true:

- Device breadth grows Operit-style (SMS/calls/weather/alarms/contacts as
  individual schemas) pushing the device set past ~40k wire chars, where the
  cold saving (~$0.0007) and per-round saving start to matter.
- The typical catalog routinely exceeds the preload ceiling, making
  deferral the normal regime — then prefer force-deferring device tools via
  `tool_search` (no new schema) over a router.
- A provider offers native deferred tool loading that does not cost an extra
  model round, removing the break-even problem entirely.

## Verdict

Design-only. The device schemas cost ~$0.000008/round cached and ~$0.00027
per cold rebuild; one extra load round at realistic prefix sizes costs more
than ~84 rounds of that saving. Existing deferral already captures the
large-catalog case. Implementing a router would spend approval-surface risk
and a prefix rebuild for negative expected value.
