# SharedVideoGalleryScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedVideoGalleryScreenshotTest.kt)

## Invariant

The shared Videos gallery displays a cached poster or a sender preview when available and uses a fallback for other clips. Opening the gallery starts no video-body requests. One tap on Download all can reach clips beyond the loaded page and waits for each request before submitting another. It skips ready, active, or retry-only items and leaves the viewer closed. A metered connection keeps the bulk action from starting and allows an individual Download tap.

The first row position stays stable and the Download all toolbar icon remains a reachable 48dp target with an accessible name, including with larger text and RTL.

When every video is on an older page, the history category still enables Download all. Back, backgrounding and a metered handover stop a queued clip before its first native request. Switching to another shared content tab lets an admitted clip finish and leaves the remaining clips cold. Validated unmetered Ethernet allows the batch, and a failed clip sent from a linked device shows Retry.

Pause and retry backoff release the batch slot while native work remains pending. Failed and storage-blocked clips keep their individual Retry controls while later clips can download. The toolbar reports an empty eligible batch. Changing the video filter, backgrounding, or moving to a metered network during the first transfer leaves the next clip cold.

[SharedMediaRetryTest](SharedMediaRetryTest.md) covers individual Download and Retry, along with opening retained video on tap.

## Owning primitive or boundary

`ui/medialibrary/SharedVideoDownloads.kt`, `ui/conversation/media/MediaVideoGridTile.kt`, `state/NativeAttachmentHistory.kt`, `state/AppAttachmentDownloads.kt`, `state/NativeAttachmentTransfers.kt` and `state/ValidatedInternetNetworkTracker.kt`
