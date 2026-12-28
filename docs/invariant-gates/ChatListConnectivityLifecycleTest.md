# ChatListConnectivityLifecycleTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListConnectivityLifecycleTest.kt)

## Invariant

The chat list revalidates connection readiness on a foreground only after a real host `ON_START` or a change of owner, account or runtime. Returning to the list from a conversation or Settings within the same foreground starts no revalidation or account catch-up, also when the foreground started offline and the network came back while the list was shown. Local SQLite chat-list streams never mark transport ready, confirmed relay drops keep Connecting visible even when catch-up fails or returns locally with zero relays, and relay reconnection triggers a fresh connected catch-up whose recovery status read must settle before Connected flashes.

## Owning primitive or boundary

`ui/chats/ConnectivityBannerEffects.kt`, `ui/chats/ConnectivityBannerState.kt`, `state/ChatListConnectionState.kt`, `state/ChatListConnectionOwner.kt`, `state/ChatsControllerLiveStream.kt`, `state/GroupSyncStatus.kt` and the host lifecycle `ui/navigation/ShellNavDisplay.kt` provides
