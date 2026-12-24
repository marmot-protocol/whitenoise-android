# ChatAvatarColorCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatAvatarColorCoverageTest.kt)

## Invariant

A chat without a picture has the same color behind its initials in chat rows, pickers and Manage storage as in its header, chat details, Edit group, profile and shared-group preview, and in the questions asked before a group change, a group review, leaving or deleting. The header has that color before the members load and keeps it afterwards. No screen takes that color from MDK's key for the selected picture.

## Owning primitive or boundary

`ChatListItem.avatarColorSeed` in `state/ChatListItem.kt`, used by `ui/chats/ChatRowAvatar.kt` and `ui/settings/ManageStorageSections.kt`; `GroupProjector.avatarColorSeed` in `core/GroupProjector.kt`, used by the conversation header, chat details and Edit group
