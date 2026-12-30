# ReceiveContentImportCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ReceiveContentImportCoverageTest.kt)

## Invariant

Composer images from a paste, a drop or the keyboard claim URIs without provider IPC on the main thread, resolve and copy them off Main behind the provider watchdog with the source provider's worker limit and the default idle limit, report a stalled or refused read as unreadable (a timed-out type lookup is never opened) so Send is not held, delete copies that finish after their read was given up, keep the combined attachment limit across concurrent drops, drop late results after an owner change or cancellation and delete their copies. However an import ends, the keyboard's read access is handed back once, after the last read.

## Owning primitive or boundary

`ui/conversation/ComposerImageDropImport.kt` and `ui/conversation/composer/ComposerImageReceiver.kt`
