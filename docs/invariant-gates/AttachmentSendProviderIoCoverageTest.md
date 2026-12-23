# AttachmentSendProviderIoCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentSendProviderIoCoverageTest.kt)

## Invariant

Staged attachment-send preparation resolves every provider MIME classification off Main, so a stalled document provider never blocks Main; per-slot failures still select the video or image notice and cancellation still ends preparation.

## Owning primitive or boundary

`ui/conversation/ConversationMediaSender.kt` `prepareStagedAttachments`
