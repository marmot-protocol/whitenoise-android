# AccountSwitchPreviewMentionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountSwitchPreviewMentionCoverageTest.kt)

## Invariant

A cold or idle-warmed account switch publishes with the target's chat-preview mention names already cached, so a mention whose public name is stored never renders as a raw npub on the first chat-list frame. Mentions past the row's preview character budget, in the same or a later paragraph, do not count toward the preload cap. A name stored or cleared after the snapshot was taken replaces the snapshot's name once the switch publishes, unless a newer name landed during that read.

## Owning primitive or boundary

`state/AccountSwitchPreviewMentions.kt` and `stageAccountSwitchLocalSnapshot` in `state/AppStateAccountSwitchPreload.kt`
