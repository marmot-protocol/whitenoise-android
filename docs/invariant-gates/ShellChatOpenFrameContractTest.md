# ShellChatOpenFrameContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellChatOpenFrameContractTest.kt)

## Invariant

Opening an ordinary chat full-width, for the first time or again, does not run the chat list screen, its top and bottom bars or its row composables again in the frame that builds the conversation or in the next four. Small parts inside a row that read their own state may still run. A background member load that changes no row does not run them again either. With two panes each open still replaces the chat on screen, and the diagnostics prompt still hides beside an open chat.

## Owning primitive or boundary

`ui/navigation/MainShell.kt`, `ui/navigation/ShellSearchOwner.kt`, `ui/common/MeasuredControlHandoff.kt`
