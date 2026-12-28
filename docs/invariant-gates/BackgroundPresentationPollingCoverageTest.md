# BackgroundPresentationPollingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/BackgroundPresentationPollingCoverageTest.kt)

## Invariant

Notification profile and remote signer collectors follow the screen lifecycle, and the poll-expiry, pending group change and diagnostics presentation timers run only in STARTED. The Agent activity sheet's page and request streams also run only in STARTED.

## Owning primitive or boundary

Notification profile, account selector, Account keys, poll votes, Group Info, Agent activity and diagnostics presentation
