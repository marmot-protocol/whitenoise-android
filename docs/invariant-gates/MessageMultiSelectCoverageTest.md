# MessageMultiSelectCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/MessageMultiSelectCoverageTest.kt)

## Invariant

Selection actions belong to the revealed transcript, and batch selection state is keyed on controller identity.

## Owning primitive or boundary

`ui/conversation/ConversationScreen.kt` selection state
