# AutomaticAvStartTimeoutTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AutomaticAvStartTimeoutTest.kt)

## Invariant

The lane of video posters, durations and waveforms follows the rule of `AvStreamStartTimeoutTest`: a worker that never identified itself keeps the lane through a binding callback and an account reset, until Android has recorded a start timeout for exactly that worker and the kernel no longer knows its process. The next request then starts a new worker.

## Owning primitive or boundary

`media/sandbox/IsolatedAutomaticAvTransport.kt` (`observeAgain`), `media/sandbox/WorkerStartTimeout.kt`
