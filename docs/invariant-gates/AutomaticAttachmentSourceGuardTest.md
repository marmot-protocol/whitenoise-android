# AutomaticAttachmentSourceGuardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AutomaticAttachmentSourceGuardTest.kt)

## Invariant

Automatic attachment scheduling, durable automatic downloads, and opened unaccepted-invite conversation surfaces (media bubbles, custom emoji, reaction artwork, GIPHY, and stickers) fail closed for unaccepted invites and blocked senders: confirmed pending invites and blocked senders finish without network fetches, transient group or block-list read failures fail closed and retry without abandoning the transfer, duplicate receipt sources run at most one bounded source check, and accepted conversations and explicit manual downloads continue working normally.

## Owning primitive or boundary

`state/AutomaticAttachmentSourceGuard.kt`, `state/AppAttachmentDownloads.kt`, `state/AttachmentPlaintextResolver.kt`, `state/ConversationAttachmentPresentation.kt`, `state/AttachmentControllerCache.kt`, `ui/conversation/media/AttachmentDownloadPolicy.kt`
