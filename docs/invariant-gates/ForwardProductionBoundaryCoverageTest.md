# ForwardProductionBoundaryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ForwardProductionBoundaryCoverageTest.kt)

## Invariant

Forwarding materializes under the source owner and publishes under the destination owner, serialized per destination and outside the shared download pool.

## Owning primitive or boundary

`state/AppForwarding.kt`, `state/AppStateForwardTransport.kt` and `state/MessageForwarding.kt`
