# TtsReadableViewportCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/TtsReadableViewportCoverageTest.kt)

## Invariant

Conversation read aloud aligns, keeps still and verifies a sentence against the interval the painted transcript fade leaves fully opaque (top fade excluded, composer occlusion kept), never against the raw clear viewport.

## Owning primitive or boundary

`ui/conversation/TranscriptEdgeFade.kt` `TranscriptEdgeFadeGeometry`, `ConversationTimelineViewport.speechBoundsInWindow`, `followTtsTargetInViewport` and its `ConversationScreen` wiring
