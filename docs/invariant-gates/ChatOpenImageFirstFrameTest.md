# ChatOpenImageFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ChatOpenImageFirstFrameTest.kt)

## Invariant

Opening a chat whose latest preview is plain text or photo media (including 16-byte OpenMLS group IDs) paints its seeded row and any cached or chat-list-prewarmed photo pixels on frame 0 without a full-screen loading overlay, warms cold persisted L2 display thumbnails in parallel with the delayed initial timeline page under a batched native retention check, and serves warmed thumbhash placeholders synchronously from cache.

## Owning primitive or boundary

`state/ConversationInitialTimeline.kt`, `state/ChatListPhotoThumbnailWarm.kt`, `state/ConversationInitialThumbnailWarm.kt`, `ui/conversation/ConversationInitialPresentation.kt`, `ui/conversation/media/MediaImageFirstFrameHelpers.kt`, `media/Thumbhash.kt`
