# FolderDragDropTargetCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/FolderDragDropTargetCoverageTest.kt)

## Invariant

A dragged folder on the production Folders screen drops on the folder under the finger from every starting row and scroll position, and the insertion gap opens there before release. Row geometry is calibrated against the lazy list, so wrapper layouts around a row cannot shift the target.

## Owning primitive or boundary

`ui/settings/FolderDragState.kt` and `ui/settings/FolderDragPlacements.kt`
