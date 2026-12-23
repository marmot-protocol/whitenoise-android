# MissingInboxRelaysCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/MissingInboxRelaysCoverageTest.kt)

## Invariant

A screen asks for a missing inbox relay list only once MDK is no longer publishing the account's setup. Until then it reads the lists again, so an account that has just signed up is not told to repair its relays.

## Owning primitive or boundary

`loadSettledRelayLists` in `ui/settings/SupportScreen.kt`
