# ComposerAttachmentPreparationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerAttachmentPreparationCoverageTest.kt)

## Invariant

Attachment preparation and pending acceptance disable actual pointer and keyboard sends, retain the caption, and restore sending when ready or rejected; text editing remains independent.

A keyboard Send that can't go out yet, because attachments are still being prepared or already sending, or the draft is empty, is not held for an unconfirmed agent model. The model recovery then reads "Use" and never strands the draft. Send reads that readiness live, so two Sends before the next frame dispatch the attachments once.

## Owning primitive or boundary

`ComposerBar`, `ComposerActionDisc`, `MediaPreviewSendBar`
