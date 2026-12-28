# TtsQuickTransportWiringCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/TtsQuickTransportWiringCoverageTest.kt)

## Invariant

A two-finger swipe on a production message row starts, pauses and resumes read-aloud, does nothing while the row is text-selecting or deleted, and holds the transcript viewport. The detector's gating terms, its resolver and start routes, the claim before reply swipe and long press, the screen and timeline-row lock hops and playback-read placement still read source.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubble.kt` gesture wiring
