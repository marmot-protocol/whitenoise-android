# StoredPhotoThumbnailTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/StoredPhotoThumbnailTest.kt)

## Invariant

A Manage storage photo row decodes its pixels from the storage listing's own target: the pixel path never pages the chat's attachment history and hands the isolated decoder MarmotKit's lease file rather than a copy on the heap, the lease is deleted once the decode returns, a lease still opening when an account reset replaces the image lane's session is never read for admission, reaches no worker and is still deleted, only a photo without pixels reads history for its thumbhash, and the row cache keeps no empty result unless the row is settled: a photo over the budget whose message has no thumbhash reads history once, a failed lookup retries. A video row that waits for its turn in the decoder holds none of the load slots photo rows need.

## Owning primitive or boundary

`ui/settings/StoredAttachmentThumbnails.kt` `rememberStoredAttachmentThumbnail` and `StoredThumbnailCache`, `media/sandbox/IsolatedMediaDecoder.kt` `fileDecoder`
