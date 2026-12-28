# ChatListInvitePinnedSectionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListInvitePinnedSectionCoverageTest.kt)

## Invariant

Incoming chat invites land below the pinned section on the mounted chat list: pins stay first in saved manual order with one divider after the last pin, invites head the unpinned rows, and accepting an invite keeps the pins in place.

## Owning primitive or boundary

`state/ChatListSorting.kt` comparator and the `ChatsScreen.kt` pinned boundary
