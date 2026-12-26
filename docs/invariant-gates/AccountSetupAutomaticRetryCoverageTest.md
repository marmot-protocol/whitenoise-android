# AccountSetupAutomaticRetryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/onboarding/setup/AccountSetupAutomaticRetryCoverageTest.kt)

## Invariant

Connectivity and foreground recovery retry an idle failed checkpoint. Pending relay previews, saved approvals and Saves refused for a changed record stay under user control, including when native state advances before Retry or Save is already in flight.

Every mount of a setup, whether first, resumed or after a restart, reads the account's selected-relays-only choice from MDK through `AccountSetupClient.selectedRelaysOnly`, keeps it through automatic retries, and shows an unreadable choice as unknown. Android keeps no copy of the choice.

## Owning primitive or boundary

`ui/onboarding/setup/AccountSetupController.kt`, `AccountSetupClient.retryFailedCheck` and `AccountSetupClient.selectedRelaysOnly`
