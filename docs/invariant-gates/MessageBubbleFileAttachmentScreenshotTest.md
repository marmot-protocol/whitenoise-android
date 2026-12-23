# MessageBubbleFileAttachmentScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleFileAttachmentScreenshotTest.kt)

## Invariant

A file card that owns the message footer ends its time at the card's bottom-end content edge on the bottom row, with any status glyph immediately before it, for sending, sent, failed and received rows and in RTL; a captioned file leaves its footer to the caption below the card.

## Owning primitive or boundary

`ui/conversation/media/FileBubbleContent.kt` metadata row (`FileMetadataRow`, `FileTrailingMetadata`)
