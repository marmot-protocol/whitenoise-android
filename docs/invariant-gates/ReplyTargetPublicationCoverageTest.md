# ReplyTargetPublicationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ReplyTargetPublicationCoverageTest.kt)

## Invariant

A text, media, poll or sticker reply never hands MDK a client token as its target: every path to an MDK call that carries a reply target is pinned. The text, retry, poll and sticker paths are exercised by `ReplyTargetForSendTest`, `ReplyTaggedSendsTest` and `ConversationSendRetryIntegrationTest`; the media retry copy and the detached dictation send stay pinned here.

## Owning primitive or boundary

`state/ReplyMessageTags.kt` `replyTargetForSend` and `snapshotReply`, used by `state/ConversationController.kt` `send` and `queueAttachments`
