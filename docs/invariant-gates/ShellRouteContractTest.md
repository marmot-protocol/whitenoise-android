# ShellRouteContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellRouteContractTest.kt)

## Invariant

A compact chat-list tap and an expanded two-pane chat switch commit the selected conversation within the tap callback, before the next composition or the destination page, while keeping conversation route keys and attachment picker state scoped to exact `(accountRef, chatId, runtimeGeneration)`. The composer remains visible while the destination transcript is blank.

## Owning primitive or boundary

`ui/navigation/MainShell.kt`, `ui/conversation/ConversationScreen.kt`
