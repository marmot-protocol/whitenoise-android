# AttachmentDownloadIntentStoreTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AttachmentDownloadIntentStoreTest.kt)

## Invariant

Durable transfer intents stay scoped to their account across store recreation: restarting one account's automatic backlog resumes only that account's cancels, and a cancel without a recorded owner stays suppressed. Main-thread open and download intent checks never enter `AttachmentDownloadIntentStore.LOCK`, so they never wait on a disk commit held under it, and an install-permission handoff still reaching disk is never reported as dispatchable.

## Owning primitive or boundary

`state/AttachmentDownloadIntentStore.kt` and `restartAutomaticAttachmentDownloads` in `state/AppState.kt`
