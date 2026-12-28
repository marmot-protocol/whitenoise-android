# ReceivedApkInstallWarningCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/ReceivedApkInstallWarningCoverageTest.kt)

## Invariant

A received APK reaches the system installer only after the reader confirms the install warning: only the warning starts the durable installer handoff, and a received APK tap opens the warning before any in-app reader, so a `.apk` labelled as text cannot reach the installer through Open externally. Shared Media and the attachment library open files through the warned opener, every holder of the raw opener has a recorded reason, every ordinary non-installable external attachment open passes through `rememberExternalAttachmentOpenConfirmation()` which asks by default and remembers an opt-out only after a successful verified handoff, host cache hits resolve MDK's native verdict for external opens while Save exports the local copy, and message-removal fences captured before materialization dismiss open confirmation prompts, release deferred files, and block dispatch if the source message expires. Both file libraries readmit a removed source after ordinary demand refuses it, and opening is a separate action.

## Owning primitive or boundary

`ui/conversation/media/ReceivedApkInstallConfirmation.kt` (`rememberInstallWarningAttachmentOpener`), `ui/conversation/media/ExternalAttachmentOpenConfirmation.kt` (`rememberExternalAttachmentOpenConfirmation`), `ui/conversation/media/AttachmentPlatformLaunchers.kt` (`rememberAttachmentOpener`, `AttachmentRemovalFence`), `state/AttachmentPlaintextResolver.kt`, `ui/conversation/media/MediaFileBubble.kt` tap routing
