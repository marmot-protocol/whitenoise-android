# ShellPaneStopContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellPaneStopContractTest.kt)

## Invariant

An open chat that the chat list covers in a wide window stays selected and composed, with its controller and draft, but is not the active conversation: nothing in it is marked read and its messages still notify. That starts as soon as a held divider leaves no readable part of the chat, before the finger lets go. Every way of opening a chat, a row, a search result or a notification, brings it on screen, while a background rebind or restore does not, and an open in an upright window or on a hinge leaves the chosen stop alone. A full-width chat closes on Back like a chat on a phone. [ShellPaneExitContractTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellPaneExitContractTest.kt) proves that Back then shows the chat list even with Settings open behind the chat, and that tapping or sharing to a hidden chat shows its messages, not the details screen it was left on. [ChatPaneDividerTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ChatPaneDividerTest.kt) proves that every drag settles on a stop and that the first half-open frame keeps both panes off the hinge. Dragging the divider runs neither the chat list nor the conversation again.

## Owning primitive or boundary

`ui/navigation/ChatPaneStops.kt`, `ui/navigation/ChatPaneMotion.kt`, `ui/navigation/MainShell.kt`
