# OpenedPeerPictureCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/OpenedPeerPictureCoverageTest.kt)

## Invariant

When MDK holds no local bytes for an accepted direct chat peer's avatar (`AvatarAvailabilityFfi.MISSING`) and did not withhold it for a blocked account (`acquisition != AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT`), pixels explicitly decoded by opening that peer's profile are reused consistently across the chat list (`ChatListItemAvatar`), the DM conversation header (`ConversationTopBar`), and conversation details/edit (`rememberConversationGroupAvatar`) with zero network fetches, while failing closed for blocked peers, withheld invites/left chats, private contact overrides, mismatched URLs, and retired cache lifetimes. Proof: [OpenedPeerPictureTest.kt](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/OpenedPeerPictureTest.kt), [OpenedPeerPictureSurfacesTest.kt](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/OpenedPeerPictureSurfacesTest.kt).

## Owning primitive or boundary

`ui/chats/OpenedPeerPicture.kt`, `ui/chats/ChatRowAvatar.kt`, `ui/conversation/ConversationTopBar.kt`, and `ui/common/GroupAvatar.kt`
