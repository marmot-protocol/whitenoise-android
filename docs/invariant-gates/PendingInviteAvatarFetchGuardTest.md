# PendingInviteAvatarFetchGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteAvatarFetchGuardTest.kt)

## Invariant

Pending or unresolved invites, blocked DM peers, unavailable block state, and blocked latest senders never trigger speculative remote HTTP(S) or Blossom avatar pre-warming, deferred profile-arrival pre-warming, first-frame seeding, or Compose avatar fetches for inviter profile URLs, legacy group URLs, or embedded published fallbacks inside owned private-contact avatar handles, while accepted unblocked chats continue fetching avatars normally.

## Owning primitive or boundary

`state/ChatListAvatarFetchEligibility.kt`, `state/ChatsControllerProjection.kt` `preWarmNotificationAvatars`, `state/AppProfilePresentations.kt`, `core/AvatarImageLoader.kt`, `state/FirstFrameGroupAvatarSeed.kt`, `ui/chats/ChatRowAvatar.kt`, `ui/common/GroupAvatar.kt`, `ui/common/GroupAvatarPresentation.kt`, `core/PrivateContactAvatarLoader.kt`
