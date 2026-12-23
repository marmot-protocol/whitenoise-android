# InlineAnimationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/InlineAnimationCoverageTest.kt)

## Invariant

The image load holder and the GIPHY row animate only from local bytes through an account-bound source, inline promotion decodes decoratively at thumbnail size only while resumed with cancellation fences, and received GIFs exceeding the automatic preview work budget route bubbles and viewer paging through `classifyViewerGifBudget` without invoking decoders until explicit fullscreen Play opens a worker-validated single-pass session with a bounded duration cap (#5365). `InlineAttachmentImageTest`, `MediaImageBubbleLatencyTest` and `ViewerGifBudgetPlaybackTest` own the behavior checks.

## Owning primitive or boundary

`ui/conversation/media/InlineAttachmentImage.kt`, `MediaImageBubbles.kt`, `RemoteGiphyMediaBubble.kt`, `MediaViewerPage.kt`, `ViewerGifPreviewBudget.kt`, `media/sandbox/WorkerAnimation.kt` and `MediaAnimationService.kt`
