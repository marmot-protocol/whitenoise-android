# OpenedInviteBlockedZeroFetchGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/OpenedInviteBlockedZeroFetchGuardTest.kt)

## Invariant

Opened pending, unresolved, optimistic-Join, or awaiting-authority invites and blocked senders or DM peers trigger zero automatic remote avatar fetches, MDK avatar acquisitions, Nostr event card relay resolutions, public JPEG preview fetches, or foreground media, GIPHY, sticker, custom-emoji, or reaction-artwork auto-downloads, while unresolved and optimistic invites preserve invite banner semantics and accepted unblocked conversations continue working normally.

## Owning primitive or boundary

`state/BlockList.kt`, `state/ConversationRemoteFetchGuard.kt`, `state/AttachmentControllerCache.kt`, `state/InviteConfirmationAuthority.kt`, `state/AttachmentPlaintextResolver.kt`, `state/ConversationAttachmentPresentation.kt`, `ui/common/Avatar.kt`, `ui/common/DurableAvatar.kt`, `ui/common/GroupAvatar.kt`, `ui/conversation/ConversationTopBar.kt`, `ui/conversation/AgentOperationRow.kt`, `ui/conversation/agent/AgentItemTimelineRow.kt`, `ui/conversation/messages/BubbleContentBlocks.kt`, `ui/conversation/messages/MessageReactionChrome.kt`, `ui/conversation/messages/MessageSenderInlinePhoto.kt`, `ui/conversation/messages/PublicJpegMessagePreviews.kt`, `ui/conversation/nostr/NostrEventCardResolver.kt`, `ui/conversation/nostr/NativePublicEventCard.kt`, `ui/conversation/media/AttachmentDownloadPolicy.kt`
