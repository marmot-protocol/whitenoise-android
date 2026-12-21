# Code structure

Several Kotlin files grew past the point where one change can be reviewed in
context. They are being split into topic files. This guide says where new code
goes, how to split a file safely and how the size ratchet keeps files from
growing back.

## Budgets

The limits match [detekt](../config/detekt/detekt.yml):

| Rule | Limit |
| --- | --- |
| `LargeClass` | 600 lines per class; the ratchet applies the same limit per file |
| `LongMethod` | 60 lines per function |
| `LongParameterList` | 5 function parameters, 6 constructor parameters |
| `TooManyFunctions` | 11 functions per file or class |

Existing violations are listed in the detekt baseline and the size ratchet
baseline. Those lists only shrink.

## Topic files

A topic file holds one concern of a larger owner, in the owner's package. The
owner keeps its state and lifecycle; topic files add behaviour as extension
functions, so call sites do not change.

- `state/AppStateForwardTargets.kt` adds `fun WhiteNoiseAppState.forwardTargets()`.
  More than 30 `state/AppState<Topic>.kt` files extend `WhiteNoiseAppState` this way.
- `state/ChatsControllerRows.kt` holds chat-list row folding and replacement as
  `internal fun ChatsController.foldChatRow(...)` and its neighbours. The
  [chat-list ownership map](chat-list-controller-ownership.md) says which
  collaborator owns each responsibility.
- `state/ConversationController<Topic>.kt` (`Send`, `Media`, `Reactions`,
  `ReadState`, ...) and `audio/ConversationDictationController<Topic>.kt`
  (`Lifecycle`, `Stop`, `Retry`, ...) follow the same shape. The
  [conversation ownership map](conversation-controller-ownership.md) covers
  that controller's collaborators.
- Screens move sections into sibling files. `ui/settings/ManageStorageSections.kt`
  defines `LazyListScope.storageUsageItems(...)` and friends for
  `ManageStorageScreen.kt`; `ui/conversation/ConversationTopBar.kt` and
  `ConversationBottomBar.kt` sit beside `ConversationScreen.kt`.

## Where new code goes

1. Find the owner and its existing topic files. Add the code to the topic file
   that matches the concern.
2. If no topic fits, create `<Owner><Topic>.kt` in the same package. Name it for
   what the code does, not for the issue number or the date.
3. Never append a new feature to a file over 600 lines. If the change needs to
   touch code that lives in such a file, move that code to a topic file first.
4. New types that are not part of an owner get their own file, named after the
   type.

## Splitting a file

Do a split as a pure move, in its own commit or PR, before any behaviour change.

- Move whole declarations. Do not rename, reorder logic or "tidy up" while moving.
- Keep visibility as narrow as before. A `private` member that a topic file now
  needs becomes `internal`, not public. Helpers used only by one topic file move
  with it and stay file-`private`.
- Keep the package, so imports and call sites stay the same.
- Screenshot goldens must not change. If a Roborazzi golden changes, the move was
  not pure.
- Source-text tests that read the file must read every split part. Use the
  existing helpers: `chatsControllerSource()` in `ChatsControllerSourceFiles.kt`,
  `conversationControllerSource()` in `SourceBlockTestHelpers.kt`, and
  `notificationDeliveryControllerFiles()` in `NotificationOwnerSourceFiles.kt`. When you split a
  file that a source test reads directly, add a helper of the same shape and
  switch the test to it in the same change.
- Update the size ratchet baseline in the same change (below).

[WhiteNoiseApp decomposition](refactoring/whitenoiseapp-decomposition.md) is a
worked plan for a large screen split.

## Size ratchet

`SourceFileSizeRatchetTest` counts lines in every Kotlin file under
`app/src/main/java`. Generated sources are not counted. A trailing newline does
not count, so the number matches `wc -l` for normally terminated files.

- A file not listed in `SourceFileSizeBaseline.kt` must stay within 600 lines.
- A listed file must stay within its recorded limit.
- When a change shrinks a listed file, lower its limit to the new count in the
  same change so the gain sticks. The test does not force this, so parallel
  changes to one file do not conflict over the exact number.
- When a listed file reaches 600 lines or fewer, or is deleted, the test fails
  until its entry is removed.

Never raise a limit and never add an entry. If the test fails because a file
grew, move the new code into a topic file or split the file first. The failure
message names the file and its current count.

`scripts/check_source_size_baseline.py` enforces that rule in the `Validate tooling
and documentation contracts` CI job: it compares the baseline with the pull
request's base and fails when an entry is added or a limit rises.

Both files live in `app/src/test/java/dev/ipf/whitenoise/android/`.

## Growth check

The ratchet and the detekt baseline let existing oversized code stay; they do
not stop it from growing inside its limit. `scripts/check_oversized_growth.py`
does, in the same CI job. For every Kotlin file under `app/src/main/java` that a
pull request changes, compared with its base:

- a file over 600 lines may keep its line count or shrink, never grow;
- a function whose body has over 60 code lines may keep its size or shrink,
  never grow. As in detekt's `LongMethod`, the parameter list, blank lines and
  comments do not count; local functions count toward the function that holds
  them. A function is compared with the base function of the same enclosing
  type, receiver and name, in the same file (or its renamed version) or in
  another changed file it was moved out of, so a function moved to a topic
  file, or a member moved there as an extension on the same type, is still
  checked.
  Overloads are told apart by parameter types; when no overload matches
  exactly, the largest one of that name is used.

There is no baseline or suppression. When a fix has to add lines to such a file
or function, move a section out first. The
[modularity skill](../.agents/skills/white-noise-android-modularity/SKILL.md)
covers splitting composables without changing their behaviour.

## UI bypass ratchet

`UiBypassRatchetTest` counts raw UI primitives per file under `ui/`: `ModalBottomSheet(`,
`TopAppBar(` variants, `Scaffold(`, raw `Dialog(`, `Toast.makeText`, `HorizontalDivider(`,
`TextField(`, `RoundedCornerShape(<n>.dp)`, `Color(0x`, the raw dropdown menus and
`fontSize =`. Each count must stay within `app/src/test/resources/ui-bypass/baseline.txt`
(one sorted `path|RULE=n` line per file). The
`ui/theme` files and the shared wrapper that owns a primitive are exempt for it.

- Use the shared component or token instead: `WhiteNoiseModalBottomSheet`,
  `WhiteNoiseSheetHeader`, `WhiteNoiseTopBar`, `WhiteNoiseScaffold`, `WhiteNoiseAlertDialog`,
  `ConfirmDialog`, `PlaybackDialog`, `WhiteNoiseDropdownMenu`, `AppDivider`,
  `WhiteNoiseTextField`, `Radii`, `MaterialTheme.colorScheme`,
  `MaterialTheme.statusColors`, `MaterialTheme.typography`. `Dimens` is the spacing
  scale and `WhiteNoiseSpacing` its semantic aliases.
- Never raise a number or add a line. When a change removes bypasses, lower the numbers in the
  same change; the test writes the current counts to `app/build/ui-bypass/baseline.proposed.txt`.
