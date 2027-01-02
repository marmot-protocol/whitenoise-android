# AttachmentHandoffSecurityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/AttachmentHandoffSecurityCoverageTest.kt)

## Invariant

MDK attachment handoff leases are served only through the dedicated non-exported `AttachmentHandoffProvider` backed by an opaque-token in-memory registry (`file_paths.xml` never exposes `Marmot/accounts/`, and its only `<files-path>` is `../no_backup/outgoing_media/`), reporting every request to `PushWakeRecoveryStart` and enforcing read-only access. `AttachmentHandoffCoordinator` shields native open and release from caller cancellation, routes cancellation to `MediaFileTransferControlFfi.cancel()`, bounds dispatched bytes, and wires account switch, sign-out, account wipe, and erase-all retirement.

## Owning primitive or boundary

`media/AttachmentHandoffProvider.kt`, `media/AttachmentHandoffRegistry.kt`, `state/AttachmentHandoffCoordinator.kt`, `state/AttachmentHandoffState.kt`, `app/src/main/AndroidManifest.xml`, `app/src/main/res/xml/file_paths.xml`
