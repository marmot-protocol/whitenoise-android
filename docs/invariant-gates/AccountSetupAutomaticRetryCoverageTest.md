# AccountSetupAutomaticRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/onboarding/setup/AccountSetupAutomaticRetryCoverageTest.kt)

## Invariant

Connectivity and foreground recovery retry an idle failed checkpoint. Pending relay previews, saved approvals and Saves refused for a changed record stay under user control, including when native state advances before Retry or Save is already in flight.

## Owning primitive or boundary

`ui/onboarding/setup/AccountSetupController.kt` and `AccountSetupClient.retryFailedCheck`
