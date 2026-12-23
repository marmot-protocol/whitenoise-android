# LocalPreviewSourceProviderAdmissionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/LocalPreviewSourceProviderAdmissionTest.kt)

## Invariant

Composer shelf and full-preview image classification route provider reads through the shared cancellable `MediaSourceAccess` provider admission gate, allowing one admitted provider operation at a time, cancelling cleanly without late publication, and releasing admission before decoder IPC.

## Owning primitive or boundary

`media/LocalPreviewSource.kt`, `ui/conversation/media/ComposerAttachmentShelf.kt`, `ui/conversation/media/MediaPreview.kt`
