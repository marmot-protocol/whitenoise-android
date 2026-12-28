# NetworkAndExternalIntentPrivacyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/NetworkAndExternalIntentPrivacyCoverageTest.kt)

## Invariant

`SafeHttpsGet` applies a uniform generic `User-Agent` (`Mozilla/5.0`) by default, GIPHY search and media fetches share that constant, no main Kotlin source declares an app-identifying `WhiteNoise` or `Dalvik` `User-Agent`, and every message-originated external URI `ACTION_VIEW` handoff (`openMarkdownLink`, `openNostrEvent`, `buildLocationWebFallbackIntent`) adds `Intent.CATEGORY_BROWSABLE`.

## Owning primitive or boundary

`core/SafeHttpsHeaders.kt`, `core/SafeHttpsGet.kt`, `media/GiphySearchClient.kt`, `ui/conversation/media/RemoteGiphyMediaBubble.kt`, `ui/MarkdownLinkPolicy.kt`, `ui/conversation/nostr/NostrEventExternalOpen.kt`, `ui/conversation/share/LocationOpenIntent.kt`
