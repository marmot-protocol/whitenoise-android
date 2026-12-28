# PlaybackPlaintextPurgeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/PlaybackPlaintextPurgeCoverageTest.kt)

## Invariant

Decrypted voice and video playback copies are written only by reviewed writers under randomized metadata-free CSPRNG filenames tracked in memory by `EphemeralPlaybackStore`, retired on playback stop, screen exit, app backgrounding, task removal, and startup sweep (including legacy files from older builds), and open-conversation expiry, the closed-group retention sweep, and both delete-for-everyone paths stop that message's voice playback and purge its copies off the main thread, fencing in-flight publications and deleting held copies on release. Once an open conversation's or the background retention sweep has started, its report and the cleanup it drives finish even if the chat closes or the sweep is cancelled, and a closed chat is not republished.

## Owning primitive or boundary

`media/EphemeralPlaybackStore.kt`, `media/PlaybackPlaintextPurge.kt`, `audio/VoicePlaybackEphemeralHold.kt`, `ui/conversation/media/EphemeralPlaybackLifecycle.kt`, `state/RemovedMessagePlaybackPurge.kt`, `state/ConversationControllerExpirySweep.kt` and `state/AppStateRetentionSweep.kt`
