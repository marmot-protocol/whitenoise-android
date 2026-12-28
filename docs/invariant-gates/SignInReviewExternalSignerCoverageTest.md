# SignInReviewExternalSignerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/SignInReviewExternalSignerCoverageTest.kt)

## Invariant

Every account type that receives sign-in review alerts, including external signers, can clear a recognized sign-in with Yes, or OK once another device answered it, without rejecting it. External signers see the same question as local keys, linking included.

## Owning primitive or boundary

`ui/devices/SignInRow.kt`, `ui/devices/LinkedDevicesRoute.kt` and `state/SignInAlertTier.kt`
