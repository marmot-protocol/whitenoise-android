# ReceivedEmojiFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ReceivedEmojiFirstFrameTest.kt)

## Invariant

A received custom emoji already shown in the open chat is a picture in the first composition when its message, quote or reaction pill returns, without another tag read, attachment read or decode. A picture is reused only for the same controller, account, chat, message, slot and content; failed reads are never kept, and kept pixels are bounded.

## Owning primitive or boundary

`ui/conversation/ReceivedEmojiArtCache.kt`, `ui/conversation/messages/ReceivedMessageEmoji.kt`, `ui/conversation/reactions/ReactionArtworkSource.kt`
