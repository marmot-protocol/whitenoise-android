# SharedVideoGalleryScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedVideoGalleryScreenshotTest.kt)

## Invariant

The shared Videos gallery displays a cached poster or a sender preview when available and uses a fallback for other clips. Opening the gallery starts no video-body requests. One tap on Download all can reach clips beyond the loaded page and waits for each request before submitting another. It skips ready, active, or retry-only items and leaves the viewer closed. A metered connection keeps the bulk action from starting and allows an individual Download tap.

The first row position stays stable and the Download all toolbar icon remains a reachable 48dp target with an accessible name, including with larger text and RTL.

[SharedMediaRetryTest](SharedMediaRetryTest.md) covers individual Download and Retry, along with opening retained video on tap.

## Owning primitive or boundary

`ui/medialibrary/SharedVideoDownloads.kt`, `ui/conversation/media/MediaVideoGridTile.kt`, `state/NativeAttachmentHistory.kt` and `state/AppAttachmentDownloads.kt`
