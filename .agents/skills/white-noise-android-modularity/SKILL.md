---
name: white-noise-android-modularity
description: Add a feature or fix to White Noise Android without growing an oversized Kotlin file or function, or split one up. Use for any change that touches a file over 600 lines or a function over 60 lines, and for refactoring work.
---

# Keep White Noise Android modular

Oversized files and functions are the main maintenance cost here. They are hard
to review, parallel pull requests conflict in them, and the largest composables
press against ART's method-size budget (`config/dex-method-budgets.json`).
Every change leaves them no larger, and a change that works in one should leave
it smaller. [Code structure](../../../docs/code-structure.md) has the budgets,
topic-file examples and ratchets.

## Rules

- A file over 600 lines or a function over 60 code lines must not grow. CI runs
  `scripts/check_oversized_growth.py` against the pull request base. It has no
  baseline or suppression: if a fix must add lines there, move an equal or larger
  part out first.
- Put a new feature in a topic file in the owning package (`<Owner><Topic>.kt`),
  not at the end of the big file. Wire it in with one call.
- Keep new functions and classes within the detekt budgets. Do not add
  `@Suppress("LongMethod")` or a detekt baseline entry for new code.
- Split as a pure move before any behaviour change: same package, narrowest
  visibility, source-text tests retargeted in the same change, and the
  `SourceFileSizeBaseline.kt` entry lowered. Never raise or add an entry.
- Move a whole cohesive section in one change. Tiny extractions that only thread
  parameters through add code without making the owner easier to read.

## Splitting composables

- Extract a section into a composable that takes what it reads. Annotate it
  `@NonRestartableComposable` when it must keep recomposing with its parent, so
  state reads keep their timing.
- Group long input lists in a `@Stable` holder. Expose mutable state as
  `var x by state` so the read still happens where the value is used.
- Do not pass many `::localFunction` references out of a large composable. The
  compiler memoizes each one against everything it captures, inside the parent's
  method, which grows it. Pass one object instead: build it each composition, keep
  it with `rememberUpdatedState` and hand children a remembered forwarder.
- Keep `remember` and effect keys and their order. Screenshot baselines must not
  change.
- When you split a screen-level composable, dispatch
  `android-release-runtime.yml` on your branch and compare its code-unit table with
  `develop`. A split that raises the parent's code units needs rework.

## Before pushing

```bash
python3 scripts/check_oversized_growth.py --base "$(git merge-base HEAD origin/develop)"
python3 scripts/check_source_size_baseline.py --base "$(git merge-base HEAD origin/develop)"
```
