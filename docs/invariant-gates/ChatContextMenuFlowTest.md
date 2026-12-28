# ChatContextMenuFlowTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatContextMenuFlowTest.kt)

## Invariant

Physical presses on one chat row move its action menu within the window in RTL. Accessibility opens at the row anchor, and a held pointer can still become a range gesture.

## Owning primitive or boundary

Chats row and action popup
