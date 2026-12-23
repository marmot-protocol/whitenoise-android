# ConversationRowSpacingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationRowSpacingTest.kt)

## Invariant

Real reversed timeline rows keep a 2 dp interval within a sender group and a 14 dp interval between groups without a separator. Activity summaries, separators, reactions and neighbor changes retain their occupied geometry.

## Owning primitive or boundary

`ui/conversation/TimelineRow.kt`, `GroupSystemTimelineRow.kt` and `GroupSystemRow.kt`
