# ShellPaneStopContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellPaneStopContractTest.kt)

## Invariant

An open chat that the chat list covers in a wide window stays selected and composed, with its controller and draft, but is not the active conversation: nothing in it is marked read and its messages still notify. Every way of opening a chat, a row, a search result or a notification, brings it on screen, while a background rebind or restore does not. A full-width chat closes on Back like a chat on a phone. Dragging the divider runs neither the chat list nor the conversation again.

## Owning primitive or boundary

`ui/navigation/ChatPaneStops.kt`, `ui/navigation/ChatPaneMotion.kt`, `ui/navigation/MainShell.kt`
