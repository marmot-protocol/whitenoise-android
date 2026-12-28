# PeerKeyChangesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PeerKeyChangesTest.kt)

## Invariant

A chat shows only key alerts recorded in its own group, so an alert about inviting a contact again stays on that contact's profile. A trust decision applies only to the exact observation, for the account and runtime that reviewed it.

## Owning primitive or boundary

`state/PeerKeyChanges.kt`
