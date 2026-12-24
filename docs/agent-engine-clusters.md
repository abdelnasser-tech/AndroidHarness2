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
