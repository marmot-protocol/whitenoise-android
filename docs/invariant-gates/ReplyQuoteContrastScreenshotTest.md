# ReplyQuoteContrastScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/screenshot/ReplyQuoteContrastScreenshotTest.kt)

## Invariant

Custom-filled text bubbles and focused text previews retain distinct reply surfaces and readable composited body/warning ink; standalone media and default/AMOLED roles stay intact.

## Owning primitive or boundary

`ui/conversation/messages/ReplyQuoteColors.kt`, `MessageBubble.kt` and `ui/conversation/replies/ReplyPreviewCard.kt`
