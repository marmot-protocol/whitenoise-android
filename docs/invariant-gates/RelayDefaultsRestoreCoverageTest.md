# RelayDefaultsRestoreCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RelayDefaultsRestoreCoverageTest.kt)

## Invariant

Restore Default Relays publishes White Noise's lists in one role-free call, so read-only or write-only markers never survive it, no relay list is seeded from the projection's account-derived `defaultRelays`, and only `whiteNoiseDefaultRelays` reads the NIP-65 constant that sign-up, sign-in, recovery and onboarding publish.

## Owning primitive or boundary

`restoreDefaultAccountRelays` and every `setAccountNip65Relays`, `setAccountInboxRelays`, `publishRelayLists` and `RelayListEditPlan` call
