# PendingInviteAvatarFetchGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteAvatarFetchGuardTest.kt)

## Invariant

Pending or unresolved invites, chats the user has left, blocked DM peers, unavailable block state, and blocked latest senders never trigger speculative remote HTTP(S) or Blossom avatar pre-warming, deferred profile-arrival pre-warming, first-frame seeding, or Compose avatar fetches for inviter profile URLs, legacy group URLs, or embedded published fallbacks inside owned private-contact avatar handles, while accepted unblocked chats continue fetching avatars normally.

`core/ChatPictureHold.kt` is the one rule for both kinds of chat: an unanswered invite, and a chat MDK reports as left, which includes a declined invite. MDK's membership is its only source, and every picture owner below asks it. A new invite to a left chat is unanswered again, and joining releases the pictures. A chat the user was removed from is not part of the rule. [LeftChatPicturesTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/LeftChatPicturesTest.kt) draws every place that shows a picture of a chat or its people, once for a left chat and once for a joined one, and leaves a chat while it is open.

A profile opened from an unanswered invite requests neither that person's picture nor their banner, in the sheet, its full-size viewers or any page opened from inside it. The invite travels with the presentation, so a recreated screen keeps the rule, and only a confirmed join releases both images in place; a decline does not. The same person's profile opened from anywhere else loads as usual. [PendingInviteProfilePathsTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteProfilePathsTest.kt) opens the profile from every part of the invite. A profile opened from a left chat follows the same rule, and one opened from a joined chat stops requesting as soon as the user leaves: [LeftChatProfilePicturesTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/LeftChatProfilePicturesTest.kt).

Everything that names people inside an unanswered invite or a left chat follows the same rule through `remotePictureBlockedFor`: message senders, reactions, poll votes, voice messages in shared content and people still waiting to join show initials, or a private photo kept on the device. Attachments and other media keep their own rule, `automaticMediaBlockedFor`, which leaving does not change. [PendingInviteListPicturesTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PendingInviteListPicturesTest.kt) draws the lists of an invite.

A message can still arrive for a chat the user has just left. Its notification reads MDK's row before it asks for a picture, and a row that cannot be read counts as withheld: [NotificationStoredSenderPictureTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationStoredSenderPictureTest.kt).

## Owning primitive or boundary

`core/ChatPictureHold.kt`, `state/ConversationRemoteFetchGuard.kt` `remotePictureBlockedFor`, `state/NotificationPictureHold.kt`, `state/ChatListAvatarFetchEligibility.kt`, `state/ChatsControllerProjection.kt` `preWarmNotificationAvatars`, `state/AppProfilePresentations.kt`, `core/AvatarImageLoader.kt`, `state/FirstFrameGroupAvatarSeed.kt`, `ui/chats/ChatRowAvatar.kt`, `ui/common/GroupAvatar.kt`, `ui/common/GroupAvatarPresentation.kt`, `core/PrivateContactAvatarLoader.kt`, `state/ProfileInviteContext.kt`, `state/PendingProfileSheet.kt` `openedFrom`, `ui/common/InvitePictureHold.kt`, `ui/profile/ProfileInvitePictures.kt`, `ui/conversation/PollVotesSheet.kt`, `ui/medialibrary/MediaLibraryVoiceTab.kt`, `ui/group/GroupInviteDeliveryUi.kt`
