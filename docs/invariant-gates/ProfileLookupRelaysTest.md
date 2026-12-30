# ProfileLookupRelaysTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ProfileLookupRelaysTest.kt)

## Invariant

Public profile lookups drop relays MarmotKit refuses and query at most the first 16 remaining relays in a single lookup, leaving lists with only allowed relays and at most 16 entries unchanged. Public post event cards drop refused relays the same way before choosing up to 4 relays to refresh the author's profile.

## Owning primitive or boundary

`profileLookupRelays` in `state/NotificationFirstPostResolution.kt` and `publicEventCardRelays` in `ui/conversation/nostr/NostrEventCardResolver.kt`, both through `relayListRefreshBatches`
