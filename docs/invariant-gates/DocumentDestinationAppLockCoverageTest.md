# DocumentDestinationAppLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/DocumentDestinationAppLockCoverageTest.kt)

## Invariant

A document destination (Save as or transcript export) chosen before lock disposal finishes the live save. One returned while locked shows one interruption notice, removes only an empty created document and never writes stale plaintext. An orphaned request never blocks the next save.

## Owning primitive or boundary

`ui/conversation/media/DocumentSaveFallback.kt` and `ui/group/ConversationTranscriptSaveAction.kt`
