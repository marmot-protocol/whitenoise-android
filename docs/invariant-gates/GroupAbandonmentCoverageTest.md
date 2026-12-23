# GroupAbandonmentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupAbandonmentCoverageTest.kt)

## Invariant

Local abandonment confirms the acting account and exact conversation, the bulk action opens the abandonment batch, and MDK's forget has one journaled call site. Where abandonment is offered and the forget paths are exercised by `ChatAbandonmentEligibilityTest`, `GroupDetailsAbandonmentTest` and `LocalGroupDeleteAbandonmentTest`.

## Owning primitive or boundary

`forgetGroupLocalWithClientCleanup` in `state/GroupLocalRemoval.kt`
