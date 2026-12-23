---
name: pattern-keys
description: Mistake log pattern keys. Search before writing, count recurrence, escalate repeats.
category: android
---

# Pattern keys

On demand only. Use these keys in the mistake log so recurrence is countable:

claim-without-capability-check, image-via-readfile, nextstep-deferred,
tool-list-mutation-cache-drop, stale-todo, stale-error-banner,
duration-overflow, approval-gate-on-reversible, same-boot-evidence-transfer,
ask-user-numbered-text, per-app-state-contradiction,
screen-control-without-permission, recursive-grep-tmp-timeout,
proxy-param-verify.

Rule: before writing a new incident or mistake entry, search memory for the
pattern key. If it exists, increment recurrence on the one canonical entry
and escalate to a rule or code guard instead of adding a duplicate. A repeat
of the same key is a guard failure, not a new mistake.
