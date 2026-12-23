# NativeEventCardResolverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NativeEventCardResolverTest.kt)

## Invariant

A card in the conversation snapshot starts Loaded on its first value, and only a card with nothing cached starts Loading. Refreshes never replace known-good content with a miss or failure, only with newer content or an authorized deletion. Cache reads are batched, a failed cache read falls through to refresh, and cancelled or superseded refresh and author results are rejected.

## Owning primitive or boundary

`ui/conversation/nostr/NostrEventCardResolver.kt` native projection lifecycle
