# ChangedGroupPictureCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChangedGroupPictureCoverageTest.kt)

## Invariant

A chat-list row never adopts a dirty presentation that still selects a replaced group picture, and a window frame gives changed stored pictures on shown rows a bounded, local-only decode opportunity before publishing.

## Owning primitive or boundary

`state/ChatListMemberPresentation.kt`, `state/ChatListItem.kt`, `state/FirstFrameDurableAvatars.kt` and `state/ChatsControllerRows.kt`
