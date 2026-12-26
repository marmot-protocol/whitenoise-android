# AttachmentSendFeedbackCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/AttachmentSendFeedbackCoverageTest.kt)

## Invariant

A tap on Send with documents staged either sends them or tells the person that it did not. A refusal between the tap and the message row keeps the documents in the composer and shows one notice, unless the person chose not to send or another notice already explained it.

## Owning primitive or boundary

`AttachmentSendAttempt`, through `ConversationStagedAttachments.confirmAndSend` and `ComposerPdfMetadataChoices.confirmThen`
