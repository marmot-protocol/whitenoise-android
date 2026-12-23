# AttachmentDownloadEscalationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentDownloadEscalationTest.kt)

## Invariant

A tap on an attachment whose automatic download is already under way asks MDK for it explicitly: a download still queuing for a slot makes its explicit request once admitted instead of the automatic one it queued with, and a file bubble tapped while its automatic download runs, or still checks its caches, escalates the transfer it joins. An escalated durable download no longer gives up on a lasting pause. Every native request an acquisition makes runs in the attachment's Cancel/Retry lane, so a Cancel waits for a request already reaching MDK and then cancels what it started.

## Owning primitive or boundary

`state/InFlightAttachmentAcquisitions.kt` `escalate`, `state/AttachmentPlaintextResolver.kt` `promoteActiveAttachmentAcquisition`, `state/NativeAttachmentTransfers.kt` `acquireNativeAttachment`, `state/ConversationAttachmentPresentation.kt` `requestAttachmentTransfer`, `state/AttachmentUserActions.kt` `admit`
