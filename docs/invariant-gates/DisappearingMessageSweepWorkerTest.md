# DisappearingMessageSweepWorkerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DisappearingMessageSweepWorkerTest.kt)

## Invariant

A background unlink that leaves no signing account cancels previously scheduled work before Activity startup. The earliest native deadline arms one wake without a battery constraint, an empty result cancels it, and the worker rechecks account admission before opening the app runtime.

## Owning primitive or boundary

`state/DisappearingMessageSweepWorker.kt`
