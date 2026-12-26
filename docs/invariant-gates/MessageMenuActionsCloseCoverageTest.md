# MessageMenuActionsCloseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageMenuActionsCloseCoverageTest.kt)

## Invariant

Every action in a message's menu closes the menu. While the chat counts the menu as open, the bubble draws a still
picture and ignores a new long-press. Forward closes it when its picker is dismissed.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubbleActionMenu.kt` action callbacks, over every `MessageActionKind`
