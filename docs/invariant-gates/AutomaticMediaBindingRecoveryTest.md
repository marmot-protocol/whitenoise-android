# AutomaticMediaBindingRecoveryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/AutomaticMediaBindingRecoveryTest.kt)

## Invariant

An automatic video or waveform request in its turn is never refused because of a worker that is already gone and unbound: it waits, within its own budget, until that worker is released. While the earlier worker may still be alive, or its unbind failed, no replacement worker binds and a new request is refused at once.

## Owning primitive or boundary

`media/sandbox/IsolatedAutomaticAvTransport.kt`
