# Android checks

Check every [AGENTS.md](../../../../AGENTS.md) rule the diff touches, including
the MDK boundary, threading, translations, screenshots, the manual checklist,
invariant gates and file size. This list adds only checks AGENTS.md does not
state. Read the sections for the areas the diff touches. A missing item is a
finding only when its trigger is reachable from this diff.

## Lifecycle and Compose

- State survives configuration change and process death where the user expects
  it to. Launch intents are not handled twice after restore.
- `remember` and effect keys match the values they read, state is hoisted to
  its owner, and no work runs on every recomposition.

## Platform

- Permissions, manifest entries, exported components, intent filters and deep
  links accept only the inputs they should.
- APIs above `minSdk` have a version guard. R8 keep rules cover new reflection
  or serialization.
- Notifications, foreground services and background work follow current
  platform limits.
- Keys and private data stay out of logs, backups and shared storage.

## UI and accessibility

- No user-visible text is hard-coded.
- Content descriptions, touch targets, font scale and RTL work.

## Tests and storage

- New behavior has a test that fails without the change. Tests are not
  deleted, skipped or weakened to pass.
- Android-side preference or schema changes migrate an existing install.
