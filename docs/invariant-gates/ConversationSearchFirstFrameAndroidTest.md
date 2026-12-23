# ConversationSearchFirstFrameAndroidTest

[Test](../../app/src/androidTest/java/dev/ipf/whitenoise/android/ui/conversation/ConversationSearchFirstFrameAndroidTest.kt)

## Invariant

The first painted transcript shows the older global search hit when its window is delayed, including when a foreground restore interrupts placement. A plain Profile Message open draws the header and composer without a spinner while the first page is held, then reveals the latest message.

## Owning primitive or boundary

`ui/conversation/ConversationSearchFocusPositioning.kt`, `ui/navigation/ProfileLastMessageReveal.kt`, and the transcript reveal gate
