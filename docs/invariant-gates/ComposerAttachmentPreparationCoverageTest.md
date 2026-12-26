# ComposerAttachmentPreparationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerAttachmentPreparationCoverageTest.kt)

## Invariant

Attachment preparation and pending acceptance disable actual pointer and keyboard sends, retain the caption, and restore sending when ready or rejected; text editing remains independent.

While an agent's model on the draft is unconfirmed, keyboard Send keeps the staged attachments and caption as the disabled Send button does, and accepting the agent's current model dispatches nothing until the next Send. An empty draft sends nothing. Send reads attachment readiness live, so two Sends before the next frame dispatch the attachments once.

## Owning primitive or boundary

`ComposerBar`, `ComposerActionDisc`, `MediaPreviewSendBar`
