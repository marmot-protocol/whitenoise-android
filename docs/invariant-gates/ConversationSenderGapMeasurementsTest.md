# ConversationSenderGapMeasurementsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationSenderGapMeasurementsTest.kt)

## Invariant

A reversed native lazy list publishes each decorative gap under its own presentation key and clears it when the gap or row is removed. A reply target remains fully visible when only its gap is clipped.

## Owning primitive or boundary

`ui/conversation/ConversationSenderGapMeasurements.kt`, `ui/conversation/ConversationTimelineViewport.kt`
