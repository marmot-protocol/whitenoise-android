# ConversationDictationTranscriptClearanceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationDictationTranscriptClearanceCoverageTest.kt)

## Invariant

The floating capsule overlays the reversed transcript: its arrival, growth and exit move no row, the list and composer keep their bounds, and fractional-density padding leaves the send projection unchanged. At the newest edge an upward drag lifts the newest row clear of the capsule and holds it; a downward drag lowers the lift before history scrolls, a short pull settles back, a fling that reaches the newest edge does not lift, the capsule's exit, shrinking or hand-back to the composer glides the lift down, navigation to an earlier message lowers it, an outgoing route keeps its lift and a short window keeps history visible. A send lands at the newest edge, keeps a reader's lift, moves past an app-owned unread landing, including when the route becomes ready later, and preserves a reader-owned history position. Drags beside the capsule scroll.

## Owning primitive or boundary

`ui/conversation/ConversationFloatingCapsuleReveal.kt`, `ui/conversation/ConversationScreen.kt`, `ui/conversation/ConversationSentMessageReveal.kt`, `ui/conversation/ConversationTailEntrance.kt`, `ui/conversation/ConversationTimelineLayout.kt`, `ui/conversation/ConversationTimelineViewport.kt`, `ui/conversation/ConversationViewportRestorationOwner.kt` and `ui/navigation/FloatingDictationAnchor.kt`
