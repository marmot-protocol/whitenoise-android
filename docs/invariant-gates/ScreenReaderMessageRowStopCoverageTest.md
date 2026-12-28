# ScreenReaderMessageRowStopCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/ScreenReaderMessageRowStopCoverageTest.kt)

## Invariant

Outside batch and text selection a message row is one screen-reader stop: the avatar, sender name, quote, edited label and reaction pills read as row text, and the row itself offers every applicable message action plus the read-aloud and link-copy actions of its text. The production timeline row is exercised for the avatar, sender stop, reaction summary, edited label and Markdown forwarding; the sender's spoken label, the quote, GIPHY edited label, plain-text forwarding, link keys and read-aloud ranking still read source.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubbleAccessibility.kt` and the row semantics in `ui/conversation/messages/MessageBubble.kt`
