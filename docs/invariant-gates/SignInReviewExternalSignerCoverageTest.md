# SignInReviewExternalSignerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/SignInReviewExternalSignerCoverageTest.kt)

## Invariant

Every account type that receives sign-in review alerts, including external signers, can clear a recognized sign-in non-destructively with Mine, don't link, Not now, or Dismiss without forcing Reject, and external signers see the same review as local keys, linking included.

## Owning primitive or boundary

`ui/devices/SignInReviewDialog.kt`, `ui/devices/LinkedDevicesRoute.kt` and `state/SignInAlertTier.kt`
