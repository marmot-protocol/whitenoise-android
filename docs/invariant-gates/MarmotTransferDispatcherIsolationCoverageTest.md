# MarmotTransferDispatcherIsolationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MarmotTransferDispatcherIsolationCoverageTest.kt)

## Invariant

Long-running media uploads, Blossom downloads, sticker/emoji-set network transfers, custom-emoji artwork uploads, `catchUpAccounts()`, `catchUpGroup()`, and per-account maintenance `pauseMaintenance`/`resumeMaintenance` calls run on the dedicated bounded `MarmotDispatchers.marmotTransfer` lane and never on `MarmotDispatchers.marmotIo`, while short local DB, projection, and commit-locked admission calls (including detached forward status/admission and custom-emoji publish) stay on `marmotIo` so saturated transfers cannot head-of-line block UI or same-chat commits.

## Owning primitive or boundary

`state/MarmotDispatchers.kt`, `state/AppStateMarmotDispatch.kt`, `state/AppState.kt` (`marmotTransfer`, `maintenanceLifecycle`), `state/ConversationControllerSend.kt`, `state/ConversationControllerMedia.kt`, `state/AppStateForwardTransport.kt`, `state/AppStatePushWakeRecovery.kt`, `state/GroupChangePrompt.kt`, `state/StickerConversationActions.kt`, `state/EmojiSetsController.kt`, and Blossom/transfer call sites
