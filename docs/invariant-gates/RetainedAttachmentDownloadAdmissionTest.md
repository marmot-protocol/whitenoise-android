# RetainedAttachmentDownloadAdmissionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/RetainedAttachmentDownloadAdmissionTest.kt)

## Invariant

Viewer memory, encrypted-disk and native-retained reads never create transient interactive transfer demand; a true miss persists demand before acquisition and clears it after success.

## Owning primitive or boundary

`state/ConversationAttachmentPresentation.kt` and `state/AttachmentPlaintextResolver.kt`
