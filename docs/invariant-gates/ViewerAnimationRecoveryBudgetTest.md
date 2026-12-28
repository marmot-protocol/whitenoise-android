# ViewerAnimationRecoveryBudgetTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ViewerAnimationRecoveryBudgetTest.kt)

## Invariant

Only system-confirmed unknown worker loss spends one automatic replacement; protocol, transport and owner-close reasons remain ineligible.

## Owning primitive or boundary

`ui/conversation/media/ViewerAnimationRecovery.kt`
