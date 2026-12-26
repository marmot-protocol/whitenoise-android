# OwnAttachmentSelfShareCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/share/OwnAttachmentSelfShareCoverageTest.kt)

## Invariant

An attachment White Noise handed to another app is admitted back as a private copy with its bytes, display name, and type, read directly from the attachment file and never through the provider, for as long as the attachment is live. Released, removed, wiped, replaced, or symlinked files stay rejected, along with guessed names or tokens, neighbouring private files, and altered URIs, so another app cannot make White Noise read and attach its own private files.

Only two own-provider attachment paths qualify beside the diagnostic ZIP from #3556: a registered handoff token under `<package>.attachment-handoff/handoff/<random token>/<name>`, or an existing attachment copy under `<package>.fileprovider/shared_media/<generated name>` with the generated unguessable name. A live attachment can be shared into more than one chat and stops importing once the message is removed or the account is wiped. Any remaining rejection, including `file://` URIs, shows a message telling people what to do instead of claiming only content-provider files are supported, and regression tests cover each point within Android platform integration with no MDK change.

## Owning primitive or boundary

`share/OwnAttachmentShareSource.kt`, `share/ShareFileImporter.kt`, `media/AttachmentHandoffRegistry.kt` and `media/AttachmentPlaintextCache.kt`
