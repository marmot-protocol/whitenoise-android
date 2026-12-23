# NostrEventCardResolverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrEventCardResolverTest.kt)

## Invariant

Public event cards stay single-flight per event, pass the authored reference to MDK unchanged, stay bounded and retryable, and are cancelled with their conversation.

## Owning primitive or boundary

`ui/conversation/nostr/NostrEventCardResolver.kt` public event resolution
