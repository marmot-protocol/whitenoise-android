# ConversationSearchFirstFrameAndroidTest

[Test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/ConversationSearchFirstFrameAndroidTest.kt)

## Invariant

The first painted transcript shows the older global search hit when its window is delayed, including when a foreground restore interrupts placement.

## Owning primitive or boundary

`ui/conversation/ConversationSearchFocusPositioning.kt` and the transcript reveal gate
