# SharedPlaintextWipeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/SharedPlaintextWipeCoverageTest.kt)

## Invariant

Destructive wipe revokes and deletes the account’s shared plaintext and private transcript staging while keeping other accounts’ copies. Disappearing-message expiry and delete-for-everyone revoke FileProvider grants and delete tracked `shared_media/` copies, age-based sweeps reap expired `shared_media/` copies, `file_paths.xml` omits `video_attachments/`, and startup reaps abandoned transcript staging including directories created by older builds.

## Owning primitive or boundary

`media/SharedPlaintextFiles.kt`, `media/SharedMediaMessageIndex.kt`, `media/TranscriptSaveStaging.kt`, `ui/conversation/media/MediaIo.kt` and `res/xml/file_paths.xml`
