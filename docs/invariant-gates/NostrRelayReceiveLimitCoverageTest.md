# NostrRelayReceiveLimitCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/nostr/NostrRelayReceiveLimitCoverageTest.kt)

## Invariant

Public relay transports enforce a receive allocation limit before WebSocket assembly during release discovery.

## Owning primitive or boundary

`NostrRelayReceiveLimit.kt`, `NostrRelayQueryClient.kt` and `ZapstoreReleaseClient.kt`
