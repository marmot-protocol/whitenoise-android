# MediaScrollCacheCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaScrollCacheCoverageTest.kt)

## Invariant

Voice duration probing keys by stable attachment identity (`accountRef`, playback key, ciphertext hash) and passes `AutomaticAvDomain.received(...)` on cold received probes; `MediaVoiceBubble` seeds duration synchronously, defers eager scroll-in decryption when local bytes and duration are present, and invalidates cached duration on corrupt or missing cache; and video poster state caches and seeds `durationMs` on `MediaThumbnail` while deferring eager scroll-in video decryption across both `MediaVideoBubble` and `MediaVideoGridTile`. After a restart, with an empty memory cache, a video whose bytes MDK holds takes its poster and length from the encrypted display-thumbnail store in the chat bubble and in the album and Shared media tile, and the tile's counting resolver sees no copy (#5974). This holds for a poster saved smaller than the bubble's decode size, until the clip is played, and for a poster and length the tile showed from memory, which it saves so a reopen with an empty memory cache copies nothing. A saved poster of a clip that is not on the phone is not shown, and a tap on its tile sends one download to MDK without opening the viewer.

## Owning primitive or boundary

`audio/VoiceDurationCache.kt`, `audio/VoicePlaybackController.kt`, `media/MediaThumbnail.kt`, `media/PersistentDisplayThumbnails.kt`, `ui/conversation/media/EphemeralPlaybackLifecycle.kt`, `ui/conversation/media/EphemeralVideoLifecycle.kt`, `ui/conversation/media/MediaVoice.kt`, `ui/conversation/media/MediaVideo.kt`, `ui/conversation/media/MediaVideoGridTile.kt`, `ui/conversation/media/PersistedVideoPoster.kt`, `ui/conversation/media/ReceivedVideoPoster.kt`
