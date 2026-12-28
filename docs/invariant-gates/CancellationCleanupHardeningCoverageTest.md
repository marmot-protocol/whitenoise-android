# CancellationCleanupHardeningCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/CancellationCleanupHardeningCoverageTest.kt)

## Invariant

Raw AV render cancellation propagates after closing streams and PCM without reporting a playback failure while real errors still fail playback; cancelled chat-upgrade probes reset their reading flag in `finally`, preserve coalesced retries without resurrecting cleared probes; pre-publish cancellation in message edits rolls back by monotonic attempt ID without clobbering equal-text newer edits or destroying live/settled predecessors while post-dispatch cancellation preserves ownership; chat-list window open/close cleanup closes handles once on the configured IO dispatcher under `NonCancellable` and folder-window cleanup is fenced to its owned instance; and periodic work scheduling suspends via `Operation.await()` with a single token-owned completion reset on pre-start or active cancellation.

## Owning primitive or boundary

`media/sandbox/RawAvRenderSession.kt`, `media/sandbox/RawAvRenderProgress.kt`, `state/ChatUpgrade.kt`, `state/ConversationControllerPendingEdit.kt`, `state/OptimisticEditAttempts.kt`, `state/ChatListWindows.kt`, `state/ChatListWindowLifetime.kt`, `state/ChatFolderWindowPaging.kt`, `WhiteNoiseApplication.kt`
