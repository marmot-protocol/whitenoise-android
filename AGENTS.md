# White Noise Android agent guide

Use the [task guide](.agents/README.md) when you need specialized instructions.
`CLAUDE.md` points here. See [README.md](README.md) for build commands.

## Architecture: minimal Android display layer

**Android owns presentation and Android platform integration. MDK owns shared
product logic**, including protocol, validation, persistence, queries, relay/media
operations and recovery. Follow [MDK's host boundary](https://github.com/marmot-protocol/mdk/blob/master/docs/marmot-architecture/overview/app-core-boundary.md#host-app-boundary).

- Render MDK state in Compose; keep only transient view/editing state here.
  Platform adapters supply inputs to MDK; they do not recreate its rules.
- Fix slow native reads in MDK. Do not add a second store/cache for protocol data;
  keep blocking binding calls off the main thread.
- Add missing shared capabilities to MDK first, then adopt a reviewed, published
  artifact via [the MarmotKit guide](docs/updating-marmotkit.md). Never edit generated bindings.
  Preserve existing compatibility adapters until native adoption is validated.

## Working and validation

- **Branch and PR routing:** Branch normal work from `origin/develop` and open
  PRs against `develop` (`--base develop`). Never bump app versions, build codes,
  or release changelogs on `develop`. `master` is production and changes only
  through `release/YYYY.MM.DD` PRs (branched from a soaked `develop` commit with
  Stable MarmotKit promoted via `just promote-stable`) or production hotfixes
  (`--base master`), merged with a regular merge commit and synced back into
  `develop` (keeping `develop`'s RC MarmotKit pin). Verify the live PR base after
  filing and before merging. See [the release flow guide](docs/release-flow.md).
- For Android UI design, implementation, and requested design reviews, use the
  [Android design skill](.agents/skills/white-noise-android-design/SKILL.md) and
  [illustrated UI guide](docs/android-ui-patterns.md). Monochrome is the default
  palette. Google Material 3 Expressive is the design standard for all UI,
  including layout, typography, spacing, shapes, components, and interaction.
  Use Android platform APIs for system-owned experiences.

- Follow [CI request policy](docs/ci-request-policy.md): batch related fixups into
  one candidate push, reuse exact-head results and request previews only for an
  actual debugging/human-test candidate. Before a `develop` PR is ready for review,
  run `just precommit` and the tests affected by the change. Record the commands
  and results in the PR. Use `ci:full` and verify the exact-head run when the
  relevant tests require the full core matrix. Device and release qualification
  use their existing workflows. Regenerate scoped screenshot baselines locally
  when CI cannot produce them.
- Preserve unrelated changes and active owners. Check live ownership with
  [issue intake](.agents/skills/issue-intake/SKILL.md) before implementing an issue.
  Follow repository signing, review and publication requirements.
- Follow existing Kotlin/Compose patterns; close subscriptions, cancel screen jobs,
  and reject late results after account/chat changes.
- Follow [change validation](.agents/skills/change-validation/SKILL.md) for
  local preflight and exact-head CI, including docs-only changes.
  State-wiping connected tests require explicit authorization.
- Before sending any preview for human testing, record two successful smoke tests
  on its exact signed APK: an in-place upgrade over a populated install using the
  latest production runtime, then a full process stop and cold restart with that same
  retained data. Both must reach usable chats without bootstrap/migration errors
  and retain the prepared account and history. Run the feature checks separately.
  Compare the candidate MarmotKit lock with the latest production release before
  requesting a stable preview. An older native reader cannot reopen a newer
  shared-preview database.
- When you add or change English strings, translate them for every shipped locale
  in the same PR. Follow [Keep shipped locales current](docs/translating.md#keep-shipped-locales-current).
- For user-visible changes, update permanent IDs in the [manual checklist](docs/manual-release-testing.md)
  and [surface inventory](docs/manual-release-testing-surfaces.json) in the same PR.
  Prefer [small scenario and source files](docs/manual-release-testing/README.md)
  instead of editing the two shared files. Both formats are validated together;
  generated aggregates are CI artifacts and must not be committed.
  Never reuse/renumber IDs; keep boxes unchecked. Run
  `python3 scripts/check_manual_test_guide.py` and
  `python3 -m unittest scripts/test_check_manual_test_guide.py scripts/test_manual_test_fragments.py`.
- For rendering changes, follow [Screenshot tests](README.md#screenshot-tests): cover
  relevant themes, RTL, font scales and UI states, regenerate/commit PNG baselines,
  and verify both distributions. The PR's **Visual changes** must show current-head
  baselines; missing-screenshot CI is blocking.
- A PR closing a bug must add or extend an [invariant gate](docs/invariant-gates.md),
  name an already-applicable registered gate (`Invariant gate: FooCoverageTest`), or
  declare `Invariant gate exemption: <reason> — <why>` with `one-off` (value or presentation
  fix, no reusable invariant), `upstream` (owned and enforced upstream) or `non-production`
  (cannot alter the reported behavior). Register every `*CoverageTest.kt`; the `Invariant gate` CI enforces both.
- Datawav PRs open draft until the draft fast lane passes, conflicts are absent
  and findings are addressed; marking ready runs the applicable ready lanes, which must
  also pass. An active queue precheck still needs full integration and any
  separate authorization enforced by the live rules.
  Recheck discussion before marking ready. Pending checks alone do not
  justify demoting a ready PR; readiness never authorizes merging.

## Reviews and agent disclosure

- A PR description, review or issue written with an agent states the model ID
  and the effort it ran at, for example `Model: claude-opus-5-5, effort: xhigh`.
  When the runtime does not expose the effort, the person who ran the agent
  states it.
- Review with [pr-review](.agents/skills/pr-review/SKILL.md). Unless someone
  asks for an independent or full review, do not review code that another
  review already covered: a
  [follow-up](.agents/skills/pr-review/SKILL.md#follow-up-reviews) covers only
  commits no [covering review](.agents/skills/pr-review/SKILL.md#covering-reviews)
  has read, and carries earlier findings until they are resolved.
- A review of someone else's PR with findings ends with a prompt the author can
  give their own agent. For each finding a rule, test or check could have
  prevented, it asks for that guard, not only a fix for that PR.
- Answer findings on your own PR with [review-feedback](.agents/skills/review-feedback/SKILL.md).
- `.claude/skills` links to `.agents/skills` for Claude Code. It needs a
  checkout with symlinks enabled (`core.symlinks=true`).

## Code structure

Follow [code structure](docs/code-structure.md) and the ownership maps for the
[conversation controller](docs/conversation-controller-ownership.md) and
[chat-list controller](docs/chat-list-controller-ownership.md).

- Use the [modularity skill](.agents/skills/white-noise-android-modularity/SKILL.md) for
  any change to a file over 600 lines or a function over 60 lines. CI fails when either grows.
- New code goes in a topic file in the owning package, never at the end of a file over 600 lines.
- Split an oversized file as a pure move first.
- Never raise or add an entry in `SourceFileSizeBaseline.kt`.
- Page chrome (top bar, scaffold, back arrow or X) follows [UI patterns](docs/ui-patterns.md).

## Task guides

- [Translations](docs/translating.md): priorities, resource checks, glossary and locale style notes, preview locales and release promotion.
- [Issue/Project triage](.agents/issue-triage.md): follow live Project 7 steering before metadata writes.
- [MarmotKit adoption](docs/updating-marmotkit.md): artifact pins and API compatibility.
- [Formal models](.agents/skills/formal-models/SKILL.md): TLA+ models under `formal/` and the replay tests that tie them to the code.
- [Performance](docs/performance.md) and [analytics](docs/product-analytics.md): measurement and MDK/host boundaries.
- [Release flow](docs/release-flow.md) and [release pipeline](docs/android-release-pipeline.md):
  `develop` RC → `master` Stable soak → `vYYYY.MM.DD` promotion, signing, artifact
  provenance and distribution gates; distribute reviewed bytes without rebuilding.
  Internal testing does not authorize public Zapstore publication.
