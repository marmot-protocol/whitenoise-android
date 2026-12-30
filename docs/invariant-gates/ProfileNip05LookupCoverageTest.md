# ProfileNip05LookupCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileNip05LookupCoverageTest.kt)

## Invariant

Opening the profile of someone who isn't a contact sends no NIP-05 request. Only a tap on the look-up action contacts the address's domain, a followed person (or the account itself) is checked on open, an unknown relationship never counts as a contact, and a matching result already in memory is shown without a request. Every production NIP-05 network lookup is one of the reviewed surfaces the test lists.

## Owning primitive or boundary

`ui/profile/ProfileNip05Check.kt` `profileNip05Status` and `rememberProfileNip05Check`, `ui/profile/ProfileSheet.kt`, `core/Nip05Resolver.kt` `resolve` and `peekCached`
