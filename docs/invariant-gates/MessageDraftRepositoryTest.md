# MessageDraftRepositoryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/MessageDraftRepositoryTest.kt)

## Invariant

Text edits retain ordered attachment IDs without reading inline bytes. A stale save retries with the current revision and attachments.

## Owning primitive or boundary

`media/editor/MessageDraftRepository.kt` text writes
