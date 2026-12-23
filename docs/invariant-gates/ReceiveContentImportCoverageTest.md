# ReceiveContentImportCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ReceiveContentImportCoverageTest.kt)

## Invariant

Composer image drops claim URIs without provider IPC on the main thread, resolve and copy them off Main, keep the combined attachment limit across concurrent drops, drop late results after an owner change or cancellation and delete their copies.

## Owning primitive or boundary

`ui/conversation/ComposerImageDropImport.kt` and the `ComposerPills` receive-content listener
