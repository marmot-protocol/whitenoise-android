# AvStreamStartTimeoutTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AvStreamStartTimeoutTest.kt)

## Invariant

A playback or transcription worker that never identified itself keeps its lane until Android shows the app a start-timeout record of exactly that worker, the kernel no longer knows any process recorded under its name, and its binding is released. A timeout, a binding callback, an account reset, another worker's record or another kind of failed start never opens the lane, and no second worker starts before that. Once all three hold, the next request starts a new worker without an app restart. If Android never shows the app the record, the lane stays held until the app restarts.

## Owning primitive or boundary

`media/sandbox/WorkerStartTimeout.kt`, `media/sandbox/KernelProcessWitness.kt` (`watchStopped`, `confirmedGone`), `media/sandbox/IsolatedAvStream.kt` (`finishIfPossible`)
