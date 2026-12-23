# MissingInboxRelaysCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/MissingInboxRelaysCoverageTest.kt)

## Invariant

A screen asks for a missing inbox relay list only once MDK is no longer publishing the account's setup, or once that setup has been unfinished for a minute. Until then it reads the lists again, so an account that has just signed up is not told to repair its relays. No screen judges a list it has read itself.

## Owning primitive or boundary

`watchReceivingRelays` in `ui/settings/RelaySetupWait.kt`
