# FocusedMessageImeOverlayTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/FocusedMessageImeOverlayTest.kt)

## Invariant

The full-height frame keeps stack geometry stable through stepped IME insets and avoids display cutouts; actions stay inert through IME handoff, and a refused hide dismisses within a bounded wait.

## Owning primitive or boundary

`ui/conversation` message menu
