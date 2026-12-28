# AvatarFetchGateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/AvatarFetchGateTest.kt)

## Invariant

A stored-avatar request waiting for a single-use worker leaves a permit available for a reusable profile decoder.

## Owning primitive or boundary

`core/AvatarFetchGate.kt` `withStoredPermit`
