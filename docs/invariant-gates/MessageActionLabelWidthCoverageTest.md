# MessageActionLabelWidthCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageActionLabelWidthCoverageTest.kt)

## Invariant

Focused-message action columns are sized from whole one-line labels in real typography and text scale: primary labels never wrap while the stack's width can hold them, the panel wraps its cells, and one full-width column precedes any wrapping.

## Owning primitive or boundary

`ui/conversation/messages/FocusedMessageActionGrid.kt` and `messageActionColumnWidths`
