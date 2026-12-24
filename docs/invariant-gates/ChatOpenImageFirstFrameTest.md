# ChatOpenImageFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ChatOpenImageFirstFrameTest.kt)

## Invariant

Opening a chat from Chats shows the first positioned timeline page together, including neighboring messages and cached or prewarmed photo pixels, without a full-screen loading overlay. The chat-list preview row alone never paints while that page is held. A message sent during that wait stays hidden too: the first draw then holds the page with the sent message below it, and the transcript stays there even when the chat has unread messages or a saved reading position. The same holds for a shared contact, and for a message sent while the chat still loads an older unread or saved message. Opened from outside Chats, the same wait shows the delayed loading indicator. A chat with a page already loaded can draw immediately. Persisted L2 display thumbnails warm while the initial timeline page is held, using a batched native retention check, and warmed thumbhash placeholders are served synchronously from cache.

## Owning primitive or boundary

`state/ConversationInitialTimeline.kt`, `state/ChatListPhotoThumbnailWarm.kt`, `state/ConversationInitialThumbnailWarm.kt`, `ui/conversation/ConversationInitialPresentation.kt`, `ui/conversation/ConversationReverseTailVisibility.kt`, `ui/conversation/ConversationTranscriptReveal.kt`, `ui/conversation/ConversationViewportRestorationEffects.kt`, `ui/conversation/media/MediaImageFirstFrameHelpers.kt`, `media/Thumbhash.kt`
