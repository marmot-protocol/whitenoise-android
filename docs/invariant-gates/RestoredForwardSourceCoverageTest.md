# RestoredForwardSourceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RestoredForwardSourceCoverageTest.kt)

## Invariant

A forward never publishes text or media whose source is gone. A restored forward checks every text source the way it checks media: a source that expired, was deleted by its sender, was invalidated or hidden, or was saved under a temporary local id is discarded with the restore notice, whether its row is loaded or must be looked up in MDK, and a still-present source restores and forwards normally. Every picker refuses confirm once a payload's saved deadline passes, an open message picker closes at that deadline, the forwarding session rechecks it right before each message is sent and on Retry, and the retention sweep clears a saved forward whose deadline has passed. [CrossAccountForwardProcessRecreationTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/CrossAccountForwardProcessRecreationTest.kt) proves the saved text deadline survives process death and that entries saved without one still decode.

## Owning primitive or boundary

`state/ForwardTextSourceValidation.kt`, `ui/conversation/messages/RestoredForwardTextValidation.kt` and `rememberRestoredForwardValidation`, `ForwardSheetSubmitCoordinator`, `ForwardSession`, and `ForwardRequestPersistence.removeExpired`
