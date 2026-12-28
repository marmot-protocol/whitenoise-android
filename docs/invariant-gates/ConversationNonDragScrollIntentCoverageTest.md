# ConversationNonDragScrollIntentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationNonDragScrollIntentCoverageTest.kt)

## Invariant

A transcript scroll that no app owner started, such as a screen-reader scroll action, focus moving past the visible rows, keyboard paging or a mouse wheel, leaves newest-message following and re-arms older paging once, as a touch drag does; coordinator, read-aloud hold and drag-selection scrolls and late-reported drags are never counted again.

## Owning primitive or boundary

`collectUnclaimedScrollRuns` in `ui/conversation/ConversationScrollCommands.kt`, `ConversationScrollMode.ownsListMovement` in `ui/conversation/ConversationScrollModel.kt`, `readerScrollIntentEffects` in `ui/conversation/ConversationScreen.kt`
