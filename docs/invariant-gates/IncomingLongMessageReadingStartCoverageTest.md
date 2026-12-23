# IncomingLongMessageReadingStartCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/IncomingLongMessageReadingStartCoverageTest.kt)

## Invariant

A live incoming append to a reader following the newest edge is measured in the reading viewport, and a row taller than that viewport lands at its beginning, not its end, as a retained reading intent that later appends and tail corrections leave in place. Short rows, own sends and history readers keep tail behaviour, and physical-tail writes keep offset zero. Jump to newest stays hidden while a landing on the newest message owns the viewport, shows when a burst lands on its first row with a newer one below, and returns before the finger lifts once the reader drags away.

## Owning primitive or boundary

`ui/conversation/ConversationIncomingAppendLanding.kt`, the append path in `ui/conversation/ConversationScreen.kt` and the reading-start ownership and `restsOnPlacedNewest` in `ui/conversation/ConversationViewportRestorationOwner.kt`
