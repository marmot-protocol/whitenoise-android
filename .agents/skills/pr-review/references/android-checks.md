# Android checks

Read the sections for the areas the diff touches. Each item names a defect to
look for and the guide that owns the rule. A missing item is a finding only
when its trigger is reachable from this diff.

## MDK boundary

- Protocol rules, validation, persistence, queries, relay and media work live
  in MDK. Flag Android code that recreates them, adds a second store or cache
  for protocol data, or edits generated bindings. See AGENTS.md and
  [updating MarmotKit](../../../../docs/updating-marmotkit.md).
- A MarmotKit pin change follows the MarmotKit guide, and `develop` keeps the
  RC pin.

## Threads, lifecycle and state

- Blocking binding calls run off the main thread.
- Subscriptions close, screen jobs cancel, and late results are rejected after
  the account or chat changes.
- State survives configuration change and process death where the user expects
  it to. Launch intents are not handled twice after restore.
- Compose: `remember` and effect keys match the values they read, state is
  hoisted to the owner, and no work runs on every recomposition.
- Shared controller changes respect the ownership maps for the
  [conversation](../../../../docs/conversation-controller-ownership.md) and
  [chat list](../../../../docs/chat-list-controller-ownership.md).

## Platform

- Permissions, manifest entries, exported components, intent filters and deep
  links accept only the inputs they should.
- APIs above `minSdk` have a version guard. R8 keep rules cover new reflection
  or serialization.
- Notifications, foreground services and background work follow current
  platform limits.
- Keys and private data stay out of logs, backups and shared storage.

## UI, strings and accessibility

- The design follows the [Android design skill](../../white-noise-android-design/SKILL.md)
  and [UI patterns](../../../../docs/ui-patterns.md). Monochrome is the default.
- New or changed English strings are translated for every shipped locale. See
  [translating](../../../../docs/translating.md#keep-shipped-locales-current).
  No user-visible text is hard-coded.
- Content descriptions, touch targets, font scale and RTL work.
- Rendering changes update screenshot baselines, and the PR's **Visual
  changes** section shows current-head baselines.
- User-visible changes add new IDs to the
  [manual release checklist](../../../../docs/manual-release-testing/README.md).
  Existing IDs are never reused or renumbered.

## Tests and gates

- New behavior has a test that fails without the change. Tests are not
  deleted, skipped or weakened to pass.
- A bug fix adds or names an [invariant gate](../../../../docs/invariant-gates.md)
  or states a valid exemption.
- No new code is appended to a file over 600 lines, and
  `SourceFileSizeBaseline.kt` gains no entry. See
  [code structure](../../../../docs/code-structure.md).

## Upgrade and storage

- Android-side preference or schema changes migrate an existing install.
- A change that affects upgrades names the in-place upgrade and cold restart
  checks from AGENTS.md before a preview goes to testers.
