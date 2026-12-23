# CompleteReactionDetailsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/CompleteReactionDetailsCoverageTest.kt)

## Invariant

The complete sheet scopes its read to the open message, refreshes beyond the bounded preview, and uses the canonical event for each reactor's artwork and the tally representative for its filter.

## Owning primitive or boundary

`ui/conversation/reactions/CompleteReactionDetailsSheet.kt` and `Reactions.kt`
