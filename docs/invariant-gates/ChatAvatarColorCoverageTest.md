# ChatAvatarColorCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatAvatarColorCoverageTest.kt)

## Invariant

A chat without a picture has the same color behind its initials in chat rows, pickers and Manage storage as in its header, chat details and profile. No screen takes that color from MDK's key for the selected picture.

## Owning primitive or boundary

`ChatListItem.avatarColorSeed` in `state/ChatListItem.kt`, used by `ui/chats/ChatRowAvatar.kt` and `ui/settings/ManageStorageSections.kt`
