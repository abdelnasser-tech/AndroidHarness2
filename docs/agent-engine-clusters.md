# AgentEngine remaining-cluster audit

Base: `ah2-80-integrate` @ `4a91a01`, AgentEngine.kt 4,977 lines.
ToolBatchRunner and ToolExecutionGuard already extracted;
`performWithPermission` (~557 lines) is in flight elsewhere and was not
touched, including its seam.

## Cluster map (pre-extraction line spans, approximate)

| Cluster | Lines | Risk | Notes |
|---|---:|---|---|
| Top-level declarations (modes, cache-diagnostics helpers, request types, missing-toolchain detection, ContextEstimate, AgentEvent) | ~332 | Low | Same-package verbatim move, zero call-site change. **Extracted this slice** to `AgentEngineTypes.kt`. |
| Constructor, state, persisted-prefix snapshots | ~260 | High | Cache-prefix identity; frozen snapshot semantics. |
| `run()` main loop | ~1,060 | Highest | Streaming, steering, guards, fold triggers interleaved. Extract only behind pinned event-sequence tests. |
| prepareRun / system prompt / commit context / estimate+compact / registry / round request | ~816 | High | Prefix construction; byte identity is a cache requirement. |
| Nudge, assistant message, auto-compact, commit results, stable/tail blocks, provider messages, loop guard, resume question, hygiene, executeCalls delegate | ~434 | Medium-high | Tail/block text is prefix-adjacent; verbatim moves only. |
| Side-question aside (ask/stream/execute) | ~220 | Medium | Self-contained-ish; provider + registry callbacks at the seam. Candidate next slice. |
| Failure guard delegate, workspace call, image text/vision fallback, hook context | ~181 | Medium | Image envelope byte-freeze interaction. |
| executeWithPermission + performWithPermission | ~590 | High | **Excluded: in flight elsewhere.** |
| Checkpoint targets, diff/pkg previews | ~105 | Medium | Called from the permission seam; wait until that lands. |
| Subagent tools + runSubagent | ~339 | Medium-high | Prefix inheritance and approval behavior. |
| compact() | ~143 | High | Fold economics and warm/cold paths. |
| Silent-write/empty-answer, context estimate, options extraction, memory query | ~146 | Low-medium | Estimate math is pinned by existing tests; candidate slice. |
| Chat/system prompt, workspace doc, model identity, runtime environment | ~337 | High | Prompt bytes are the cache prefix. |
| InstallApproval tail | ~3 | Low | Left in place; adjacent to the permission seam. |

## This slice

Moved the top-level declaration block (332 lines) verbatim to
`AgentEngineTypes.kt`, same package, plus a source-pin test
(`AgentEngineTypesExtractionTest`). AgentEngine.kt: 4,977 → 4,644
lines (one now-unused import removed). No prompt, tool, schema, wire,
settings, or cache-prefix change; no behavior change by construction
(moved block verified byte-verbatim against the base).

## Suggested next slices, safest first

1. Context-estimate/options/memory-query helpers (~146 lines), behind
   existing estimate pins.
2. Side-question aside cluster (~220 lines) with provider/registry
   callbacks, event sequence pinned.
3. Checkpoint/diff previews, after the performWithPermission work
   lands and its seam settles.
4. Subagent cluster, only with prefix-inheritance tests.
5. `run()` and prompt construction last, in small verbatim pieces with
   byte-identity pins.

## Prompt-cluster audit (ah2-pool-promptaudit, base 0f1cfdd, engine 3,838 lines)

| Cluster | Span | Lines | Risk | Notes |
|---|---:|---:|---|---|
| prepareRun | 1367-1638 | ~272 | High | Orchestrates frozen prefix, registry, compaction; many engine members. Extract last, behind byte pins. |
| runSystemPrompt | 1639-1751 | ~113 | High | Frozen-system build/adoption. |
| commitHarnessContext | 1752-1822 | ~71 | High | Commits stable context once per version. |
| estimateAndMaybeCompact / runRegistry / roundRequest | 1823-2134 | ~312 | High | Fold + request assembly. |
| stableBlock/tailBlock/loopTail | 2341-2397 | ~42 | Low | Pure builders. **Extracted this slice** to PromptBlocks.kt with byte-exact tests. |
| chatSystemPrompt | 3499-3551 | ~53 | High | Chat prefix bytes. |
| systemPrompt | 3552-3677 | ~126 | High | Code prefix bytes. |
| readWorkspaceDoc/modelIdentity | 3678-3695 | ~18 | Low | Pure-ish. **Extracted this slice.** |
| runtimeEnvironment | 3698-3795 | ~98 | High | Live-environment prefix text; device/linux/shizuku members. Host-seam candidate next. |

Audit find (not changed): saved-memory wording exists in three places
(stableBlock, chatSystemPrompt, systemPrompt) with differing separator
bytes/headings — drift risk; unifying is a deliberate prefix-byte change
per path, not a refactor, so it needs its own decision.

This slice: PromptBlocks.kt (59 lines), engine 3,838 -> 3,806, delegates
keep every call site; string-literal multiset old engine == new
engine+PromptBlocks (script-verified); PromptBlocksTest pins output
bytes exactly.
## run() sub-cluster audit (ah2-pool-runloopaudit)

Base: `ah2-80-integrate` @ `0f1cfdd`, AgentEngine.kt 3,838 lines,
`run()` at lines 307-1366 (~1,060). Line spans below are pre-slice.

| Sub-cluster | Lines | Risk | Notes |
|---|---:|---|---|
| Signature, channelFlow, prepareRun handoff, finally hook | ~307-360, 1355-1366 | High | Event-flow ownership; leave. |
| PreparedRun state aliasing + loop-state init | ~360-445 | High | Delegated vars keep closures consistent; leave. |
| takeSteering local function | ~445-460 | Medium | Captures working/emit/failure caches; extract only with a host seam. |
| Round preparation: subagent delivery, iteration cap, steering, hygiene defer/relieve, mode, roundRequest, blocked tools, harness tail, provider messages, pending prefix, stop check | ~460-585 | High | Prefix-adjacent; pure pieces extracted this slice (relieve count, exec workspace, blocked tools, pending prefix). |
| Compaction step + fold schema adoption + prefix re-prepare | ~585-650 | Highest | Fold economics + prefix identity; pending-prefix call extracted, rest leave. |
| Stream state, codeReady/codeDelta/blockPreviews/answerText, streamEventHandler | ~650-860 | Highest | Captures ~20 round vars; event sequence is the behavior. Extract only behind pinned event-sequence tests. |
| Request attempt loop (requestRound local function) | ~860-985 | Highest | Retry/key-pinning/stall recovery; stall-window computation extracted, rest leave. |
| Image-count eviction + vision fallback | ~985-1060 | High | Prefix rewrite paths; hard-cap formula + pending-prefix calls extracted. |
| Overflow recover, silent-write mark, alias normalize, file-block drain, round log | ~1060-1100 | Medium | Mostly delegates already. |
| finalGuardsAndCommit local function | ~1100-1230 | Highest | Nudges, bounded-choice carding, commit bytes; separate bytecode by design. Leave. |
| Terminal decision (failure/nudge/steering/Stop hook/todo closure/Finished) | ~1230-1300 | High | Continue/break control flow cannot move without a result type; leave. |
| executeRound local function | ~1300-1355 | High | Answer-only gate, executeCalls, commit results, loop outcome. Leave. |

### This slice

Moved the small pure sub-clusters verbatim to `RunLoopHelpers.kt`
(image-relief count with lazy estimate/ceiling, exec-workspace
selection, round blocked-tool additions, the four pending
cache-prefix preparations with identity/hash evaluation order
preserved, stall windows, image-count hard cap), plus
`RunLoopHelpersTest` behavior/source pins. AgentEngine.kt:
3,838 -> 3,806 lines. No prompt, tool, schema, wire, settings, or
cache-prefix change; request bytes and event sequence unchanged by
construction. Remaining run() extraction order, safest first:
takeSteering behind a host seam, then stream-event handling only
with pinned event-sequence tests; finalGuardsAndCommit,
executeRound, and the terminal decision last.

## prepareRun/runSystemPrompt/commitHarnessContext audit (ah2-pool-preparerun)

Base: `ah2-80-integrate` @ `1091772`, AgentEngine.kt 3,098 lines.
Line spans below are pre-slice.

| Sub-cluster | Span | Lines | Risk | Notes |
|---|---:|---:|---|---|
| `PreparedRun` holder | 1279-1330 | ~52 | Medium | Loop locals delegate to its vars; move only with prepareRun. |
| `prepareRun` | 1332-1602 | ~271 | Highest | Settings snapshot, config/skill freeze, session-start/message hooks, emit + blocked-prompt exit, budget/anchor state, worldbook match/tail/stable pin, system-prompt call, scoped search/fetch/browser, model-capability gate, history resolve/image strip, registry/provider construction. ~15 engine members; extract last, in pieces behind byte pins. |
| `runSystemPrompt` | 1604-1704 | ~101 | High | bodiesHash field hashing, SystemKeyInputs assembly, frozen getOrBuild with worldbook prepend/append, components swap, caveman transform. Host seam needs frozenSystemCache/registry/repoMap/universalMemory plus chat/system prompt callbacks; next candidate. |
| `HarnessTail` + `commitHarnessContext` | 1706-1769 | ~64 | Medium-high | Stable-section commit once per version + ephemeral tail. Only engine dependency is universalMemory. **Extracted this slice** to `HarnessTailCommitter.kt`. |

This slice: `HarnessTailCommitter.kt` (92 lines), engine 3,098 -> 3,071
lines, delegate keeps the single call site; moved body verified
byte-identical after reversing the host/PromptBlocks/round-field
substitutions, string-literal multiset old engine == new engine +
committer (script-verified). `HarnessTailCommitterExtractionTest`
pins committed-section and tail bytes exactly, hook event shape,
early-notice order, supplied-memory reset, and safe-call
non-evaluation of memoryChars/countMemoryUse with no memory
repository. No prompt, tool, schema, wire, settings, or cache-prefix
change. Remaining order, safest first: runSystemPrompt behind a host
seam, then prepareRun in pieces (worldbook stable pin and scoped-tool
construction first), PreparedRun holder with prepareRun last.
