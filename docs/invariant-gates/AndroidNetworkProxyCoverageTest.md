# AndroidNetworkProxyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/AndroidNetworkProxyCoverageTest.kt)

## Invariant

Every Android-owned outbound HTTP, WebSocket, and DNS path outside MDK (`SafeHttpsGet`, Zapstore release discovery and APK self-updates, public Nostr event media, MapLibre location-picker tiles, and relay URL resolve-time checks) routes through `AppNetworkPolicy` and `AppNetworkTransport`, and `WhiteNoiseApplication.onCreate` binds `AppNetworkPolicy` at process startup.

Under an unauthenticated required SOCKS5 proxy, Android-owned transports tunnel through the configured proxy (using Tor SOCKS5 `RESOLVE` without local DNS when `torEgress` is enabled) and never fall back to direct connections. Under an authenticated required proxy or unavailable network policy, Android-owned transports fail closed before any DNS or socket call. Local relay DNS checks in `RelayUrlPolicy` are skipped whenever a required or fail-closed policy is active. [AppNetworkPolicyTransportTest](../../app/src/test/java/dev/ipf/whitenoise/android/core/AppNetworkPolicyTransportTest.kt) verifies the SOCKS5/Tor wire behavior and fail-closed paths against a local mock proxy.

## Owning primitive or boundary

`core/AppNetworkPolicy.kt`, `core/AppNetworkTransport.kt`, `core/Socks5Client.kt`, `core/SafeHttpsGet.kt`, `state/RelayUrlPolicy.kt`, `WhiteNoiseApplication.kt`, `ui/conversation/nostr/NostrEventMediaTransport.kt`, `ui/conversation/share/PickerMapNetwork.kt`, `updates/ZapstoreReleaseClient.kt`, `app/src/zapstore/.../updates/AppSelfUpdateDownloader.kt`
