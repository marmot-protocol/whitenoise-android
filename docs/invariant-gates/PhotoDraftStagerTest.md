# PhotoDraftStagerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/PhotoDraftStagerTest.kt)

## Invariant

A staged photo pick owns its editor source lease from the moment the store takes it, so a pick cancelled or rejected before its draft commits releases the source exactly once; already-hashed or existing native draft IDs stay idempotent instead of double-hashing into duplicate draft attachments; the provider display-name query runs off the picking thread under a deadline with at most two stalled lookups, and a stalled provider yields the fallback name instead of holding the pick.

## Owning primitive or boundary

`media/editor/PhotoDraftStager.kt` `stage`, `stageBytes`, `stagedPhotoAttachmentId` and `queryDisplayName`
