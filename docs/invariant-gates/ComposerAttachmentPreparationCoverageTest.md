# ComposerAttachmentPreparationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerAttachmentPreparationCoverageTest.kt)

## Invariant

Attachment preparation and pending acceptance disable actual pointer and keyboard sends, retain the caption, and restore sending when ready or rejected; text editing remains independent.

## Owning primitive or boundary

`ComposerBar`, `ComposerActionDisc`, `MediaPreviewSendBar`
