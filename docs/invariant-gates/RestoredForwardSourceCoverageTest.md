# RestoredForwardSourceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RestoredForwardSourceCoverageTest.kt)

## Invariant

A forward never publishes text or media whose source is gone. A restored forward checks every text source the way it checks media: a source that expired, was deleted by its sender, was invalidated or hidden, or was saved under a temporary local id is discarded with the restore notice, whether its row is loaded or must be looked up in MDK. A source that is still present restores and forwards normally, including one that was edited or only failed to send. A forward saved without a text deadline learns it from the source row. Every picker refuses confirm once a payload's deadline passes, and an open message picker closes, and refuses a confirm already on screen, at that deadline or once its source is deleted or invalidated, reading the controller's indexed row so a held timeline publication cannot hide the change. A restored forward checks its text sources after its media at confirm, so a text source deleted while the media checks run is still caught ([RestoredMixedForwardSubmitTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/RestoredMixedForwardSubmitTest.kt)). The forward transport rechecks the deadline on the native lane right before each new admission's call, on the first attempt and on Retry, while a message MDK already owns still counts as sent. The retention sweep clears a saved forward whose deadline has passed before it goes on. [CrossAccountForwardProcessRecreationTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/CrossAccountForwardProcessRecreationTest.kt) proves the saved text deadline survives process death and that entries saved without one still decode.

## Owning primitive or boundary

`state/ForwardTextSourceValidation.kt`, `ui/conversation/messages/RestoredForwardTextValidation.kt` and `rememberRestoredForwardValidation`, `ForwardSheetSubmitCoordinator`, `ForwardSession`, and `ForwardRequestPersistence.removeExpired`
