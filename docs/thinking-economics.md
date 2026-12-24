# Routine-turn thinking economics (muse-ember-1.1)

Pool slice, 2026-12-23. Prices from `ModelsDev.kt`: uncached input
$0.07/1M, cached input $0.002/1M, output $0.35/1M **including thinking**.
User setup: thinking level 3, 1M context, tools on.

## The one number that frames everything

1,000 thinking tokens cost $0.00035 — the same as **175,000 cached
input tokens**. A whole 400k-token cached prefix resend costs $0.0008,
about 2,300 thinking tokens. Cache work protects the $0.0008; thinking
is where routine-turn money actually goes. Conversely, one cold prefix
miss at 456k costs ~$0.031 extra ≈ 89,000 thinking tokens, so nothing
below may trade prefix stability for thinking savings.

## Where thinking is spent (proven in code)

| Path | Thinking today | Routine? |
|---|---|---|
| Main agent loop, every tool round | User level (3) | No — this is the work |
| Subagents | Inherit main level (`subOptions = requestOptions.copy(...)`) | No — real delegated work |
| Guard reprompts (action ladder / incident) | Main level, ≤2 send-backs | Borderline — final-answer quality |
| Warm side question (`/btw`) | Replays main level | User-facing answer; keep |
| Warm goal check (GoalJudge) | Replayed main level | **Yes — structured verdict** |
| Warm compaction summary | Replayed main level | **Yes — transcript path already OFF** |
| Transcript compaction, keepalive ping, functional vision, prompt improver, automation planner, live mode, cold aside | OFF | Already minimal |

Two inconsistencies stood out: the same summary task paid main-level
thinking when the prefix replayed warm and zero when it fell back to
transcript; and a goal check — strict JSON verdict over app-collected
evidence, with deterministic gates after it — paid the same reasoning
level as the work it was judging.

## Why params can change without spending the cache hit

The warm-replay comments claimed changing generation options "would
spend the cache hit." That is disproven inside this codebase:
keepalive pings replay the exact prefix with thinking forced off and
`max_output_tokens=1` and hit 100% on device. Prompt cache keys on
prefix bytes (system + tools + history) and the routing key, not on
reasoning effort or output cap. So routine auxiliary requests can dial
thinking down while keeping routing class, retention, and prefix
byte-identical. The main chat's own params stay frozen per chat —
nothing here touches a main turn.

## Implemented (this slice)

1. **Warm compaction summary: thinking forced off** (`warmOptions` +
   the `summarize()` copy site), aligning with the transcript path.
   A functional-model thinking override still wins. Bonus: reasoning
   tokens no longer eat the summary's fitted output budget, which
   could cut the summary and force a cold transcript fallback.
2. **Warm goal check: thinking capped at Low** (`GoalJudge.warmOptions`;
   side questions deliberately uncapped). Levels at/below Low unchanged.

Savings are parametric — no device reasoning-token distribution exists
in the repo yet. At $0.35/1M: every 1,000 thinking tokens avoided =
$0.00035. A fold whose warm summary would have thought 2,000–8,000
tokens saves $0.0007–$0.0028 per fold; a goal check capped from a
1,000–2,000-token think to a Low think saves a similar fraction per
check, and goal checks run every goal turn. Small per event, but both
are pure waste classes: zero quality surface the user asked for.

Quality risk, honestly: summary detail at 210:1 compression is the
real exposure. The transcript path has always summarized thinking-off,
so warm summaries now match the quality floor the app already ships;
the shared preserve list (previous pool slice) is the mitigation. If
device folds lose identifiers, the lever is a functional-model
thinking override for compaction, not restoring main-level thinking.

## Levers considered and rejected

- **Per-round effort switching in the main loop** (classify tool-result
  continuation rounds as routine, dial down): classification errors
  tax exactly the hard rounds, params churn per round invites
  diagnostic/routing surprises, and it second-guesses the user's
  explicit level-3 choice. Rejected.
- **Subagent thinking cap**: subagents do real research/build work;
  capping trades the quality the user delegated for. Rejected.
- **Guard-reprompt dial-down**: reprompts are rare (≤2/turn, only on
  a blocked draft) and produce the final answer. Rejected.
- **Reasoning summary Detailed → Concise**: real but user-setting
  territory; already advised in chat. Summary tokens bill at output
  rate, so every 500 summary tokens/round avoided = $0.000175/round —
  over a 10-round turn, comparable to the two fixes above. The user's
  call, not a code change.
- **New "routine thinking" setting**: no new settings unless named.

## Recommendation / next measurement

Ship the two caps. Before any bigger lever, measure: `reasoningTokens`
is already recorded per message (`GenerationMetadata`), so one device
export can give the real distribution by cache class (main / subagent
/ aside / compaction). If main-loop thinking per round is routinely
>4,000 tokens on tool-continuation rounds, revisit with data; until
then the main loop stays at the user's chosen level.
