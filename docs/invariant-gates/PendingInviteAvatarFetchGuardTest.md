# PendingInviteAvatarFetchGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteAvatarFetchGuardTest.kt)

## Invariant

Pending or unresolved invites, blocked DM peers, unavailable block state, and blocked latest senders never trigger speculative remote HTTP(S) or Blossom avatar pre-warming, deferred profile-arrival pre-warming, first-frame seeding, or Compose avatar fetches for inviter profile URLs, legacy group URLs, or embedded published fallbacks inside owned private-contact avatar handles, while accepted unblocked chats continue fetching avatars normally.

A profile opened from an unanswered invite requests neither that person's picture nor their banner, in the sheet, its full-size viewers or any page opened from inside it. The invite travels with the presentation, so a recreated screen keeps the rule, and only a confirmed join releases both images in place; a decline does not. The same person's profile opened from anywhere else loads as usual. [PendingInviteProfilePathsTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteProfilePathsTest.kt) opens the profile from every part of the invite.

A list that names people inside an unanswered invite follows the same rule through `automaticMediaBlockedFor`: poll votes, voice messages in shared content and people still waiting to join show initials, or a private photo kept on the device, until the invite is accepted. [PendingInviteListPicturesTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteListPicturesTest.kt) draws each of them.

## Owning primitive or boundary

`state/ChatListAvatarFetchEligibility.kt`, `state/ChatsControllerProjection.kt` `preWarmNotificationAvatars`, `state/AppProfilePresentations.kt`, `core/AvatarImageLoader.kt`, `state/FirstFrameGroupAvatarSeed.kt`, `ui/chats/ChatRowAvatar.kt`, `ui/common/GroupAvatar.kt`, `ui/common/GroupAvatarPresentation.kt`, `core/PrivateContactAvatarLoader.kt`, `state/ProfileInviteContext.kt`, `state/PendingProfileSheet.kt` `openedFrom`, `ui/common/InvitePictureHold.kt`, `ui/profile/ProfileInvitePictures.kt`, `ui/conversation/PollVotesSheet.kt`, `ui/medialibrary/MediaLibraryVoiceTab.kt`, `ui/group/GroupInviteDeliveryUi.kt`
