# ChatListRelayRecoveryLifecycleTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListRelayRecoveryLifecycleTest.kt)

## Invariant

Confirmed relay drops keep Connecting visible without zero-relay catch-ups, reconnects run one fresh connected catch-up whose 30s catching-up cap never trips before Ready on the main Looper, recovery reads settle before Connected flashes, and returning during Updating without a prior disconnect clears straight to Hidden.

## Owning primitive or boundary

`state/ChatListConnectionOwner.kt`, `ui/chats/ConnectivityBannerEffects.kt`, `ui/chats/ConnectivityBannerReducer.kt` and `ui/chats/ConnectivityBannerState.kt`
