# FocusedMessageLiftCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/FocusedMessageLiftCoverageTest.kt)

## Invariant

One drawn picture travels from the visible source to the menu and returns to the source's current position, except when handed off to an edit overlay, which skips the return flight and restores the transcript row immediately. While the production popup waits for its preview, the backdrop stays clear, commands stay inert, and an outside tap can dismiss it.

## Owning primitive or boundary

Focused message lift
