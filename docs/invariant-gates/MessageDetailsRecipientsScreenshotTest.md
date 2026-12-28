# MessageDetailsRecipientsScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/screenshot/MessageDetailsRecipientsScreenshotTest.kt)

## Invariant

Message info builds rows, names and picture requests only for the recipients on or near the screen, lists every recipient once in the prepared order, and draws them as one card.

## Owning primitive or boundary

`ui/conversation/messages/MessageDetailsScreen.kt`
