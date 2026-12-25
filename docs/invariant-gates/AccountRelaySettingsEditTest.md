# AccountRelaySettingsEditTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountRelaySettingsEditTest.kt)

## Invariant

A relay edit in Settings never publishes a replacement that drops relays the person already published. An edit starts from the whole declared list, read-only entries included, and publishes nothing when that list cannot be read. Before the first edit of a list the cache reports as missing, the published lists are read from relays. A failed read publishes nothing, and so does a cache that cannot be read. A list that no read finds is published only after the person confirms a new one.

## Owning primitive or boundary

`addAccountRelays` and `publishAccountRelays` in `state/AppStateRelayLists.kt`, and `readUnseenRelayLists` in `state/UnseenRelayListRead.kt`
