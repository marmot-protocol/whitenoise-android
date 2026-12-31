# EditorSourceStoreCrashTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/EditorSourceStoreCrashTest.kt)

## Invariant

The process may stop before or after any write of a photo-editor stage, release or startup reconciliation. After the next reconciliation every original still stored has a record, no original without a live draft remains, and every original a live draft uses is kept. An original that cannot be deleted keeps its record and reports the cleanup as unfinished.

## Owning primitive or boundary

`media/editor/EditorSourceStore.kt` `stageBytes`, `release`, `reconcile` and `retireLocked`
