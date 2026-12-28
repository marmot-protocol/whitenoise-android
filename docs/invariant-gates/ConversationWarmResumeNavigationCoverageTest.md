# ConversationWarmResumeNavigationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationWarmResumeNavigationCoverageTest.kt)

## Invariant

A retained unlocked same-owner frame is released before timeline/IME settlement; deferred correction cannot survive newer navigation intent.

## Owning primitive or boundary

`ConversationForegroundRestoreEffects`, `ConversationScrollCoordinator`; actual Back/live-draw integration in `ConversationRetainedTranscriptFirstFrameAndroidTest`.
