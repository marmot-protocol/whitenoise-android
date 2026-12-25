# Invariant gates

An invariant gate is a test that enforces a behavioral rule across every call
site that could break it. Most gates are
source-inspecting `*CoverageTest.kt` classes built on
[`SourceBlockTestHelpers.kt`](../app/src/test/java/dev/ipf/whitenoise/android/SourceBlockTestHelpers.kt).
Read production files with `appModuleSource("src/main/...")`, which works from
the module and repository working directories and fails when the file is
missing. Slice them with `functionBody` or `kotlinBlockFrom`, which fail when
the declaration is gone; `substringAfter` returns the whole file when its
marker disappears, so the gate keeps passing against the wrong text.
Each [gate record](invariant-gates/) describes its invariant and names the
production primitive or boundary it protects.

## Bug-fix requirement

Show that a new timing regression fails at its intended assertion before the fix
and passes with the fix. In Compose tests with a paused clock, publish state
changes before advancing the next frame.

A pull request that closes a bug (an issue with the native `Bug` type or the
`bug` label) must do one of the following, stated in its description as a single
line of visible prose at the start of a line:

1. **Add or extend a gate.** Change a registered test, or add a new
   `*CoverageTest.kt` and its gate record. The changed registered test file
   satisfies the check, and naming the gate is still recommended:
   `Invariant gate: FooCoverageTest`.
2. **Name an already-applicable gate.** When an existing registered gate already
   enforces the invariant the fix restores, name it:
   `Invariant gate: FooCoverageTest` (several names may be comma-separated, and
   each may be in backticks or a Markdown link). To add an explanation, separate
   it with a spaced dash: `Invariant gate: FooCoverageTest — already covers this`.
   Any other trailing text becomes part of the name and fails as unregistered.
   Every name must be a registered gate.
3. **Declare an allowed exemption** with one reason key and an explanation:
   `Invariant gate exemption: <reason> — <why no reusable gate applies>`. The
   explanation needs at least ten visible characters once whitespace and
   zero-width or other invisible characters are removed, and it cannot be
   punctuation alone.

The checker reads the description as GitHub renders it, as a best effort rather
than a full Markdown renderer. It ignores text GitHub does not show: fenced code
blocks, HTML comments (including the short `<!-->` form), HTML tags and their
attributes (even when an attribute spans lines), and link reference definitions
with their titles. GitHub shows `<script>` and `<style>` blocks as plain text,
and text inside an expandable `<details>` block counts because readers can open
it, so declarations in either are counted. Write the declaration as a plain
line; a list marker, blockquote, bold label or indented code block in front of
it is not recognised.

| Reason key | When it applies |
| --- | --- |
| `one-off` | A one-off value or presentation correction for which no reusable behavioral invariant exists. |
| `upstream` | The behavior is owned and enforced upstream, for example in MDK. |
| `non-production` | A source-only or non-production change (tests, tooling, docs, CI) that cannot alter the reported behavior. |

An invariant already enforced by a registered gate is declared with
`Invariant gate:` (path 2), not with an exemption. An unexplained `none` or an
unknown reason key fails the check.

The `Invariant gate` workflow
([`invariant-gate.yml`](../.github/workflows/invariant-gate.yml)) runs
[`check-invariant-gate.js`](../.github/scripts/check-invariant-gate.js) on every
pull request to `develop` or `master`, including description edits. It reads
closing issue references through the GitHub API, so it needs no secrets and runs
on fork pull requests. Pull requests that close no bug, such as feature-only
work, pass without a declaration.

What is protected, and how:

- **Checker script and its tests:** run from the base revision, so a pull request
  cannot change the code that judges it. The one exception is bootstrap, when the
  base does not have the checker yet (only the pull request that adds it). In
  that case the job runs the proposed checker and logs a warning.
- **Registry:** the checker reads the pull request's [gate records](invariant-gates/)
  as text through the API at its head commit. Older heads can still use the
  original registry table. Only Kotlin tests
  under `app/src/test` or `app/src/androidTest` count as gates, both here and in
  `InvariantGateRegistryTest`.
- **Workflow file:** the job uses the `pull_request` event, so a pull request's
  own copy of `invariant-gate.yml` decides what runs. Changes to it are
  protected only by review, like every other workflow. Admins can make the check
  enforceable by requiring `Bug-fix invariant gate` in branch protection. The
  check is separate from, and does not change, the visual-evidence gate in
  [Screenshot tests](../README.md#screenshot-tests).

## Maintaining the registry

[`InvariantGateRegistryTest`](../app/src/test/java/dev/ipf/whitenoise/android/InvariantGateRegistryTest.kt)
runs in the ordinary unit suite and fails when a `*CoverageTest.kt` file is not
registered, a gate name or path appears twice, a record points outside the
Kotlin test roots or to a missing test, its name differs from the test filename,
or its invariant or owner is blank. The records are declared Gradle inputs of
every unit-test task so registry-only edits invalidate cached results. Every
instrumented Kotlin source is also an input: registered gates need not use the
`CoverageTest` suffix, so their deletion or rename must invalidate validation.
`scripts/test_android_ci_gate.py` checks that both inputs stay declared.

- **Add.** Put the test and its matching `invariant-gates/<GateName>.md` in the
  same PR. Use the existing test filename without `.kt` as the heading and
  Markdown filename. Keep the `Test` link relative to the record and include
  an `Invariant` section and an `Owning primitive or boundary` section. State
  the reusable rule and its production owner. Use `None` if there is no
  single owner. Any eligible test can be registered when it protects a rule.
- **Update or rename.** Edit the one record for that test. When a test moves
  or changes name, update its record and link in the same PR.
- **Link every proof.** When more than one test proves an invariant, link each
  of the others in the `Invariant` section of its record.
- **Retire.** Remove a record in the PR that deletes or folds its test, and name
  the replacement gate in the PR description when the invariant survives.
  Keep the record when fixing a failing gate.

## Registry

[Browse the gate records](invariant-gates/).
