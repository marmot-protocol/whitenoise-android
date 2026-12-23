# ChatsControllerOptimisticArchiveTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatsControllerOptimisticArchiveTest.kt)

## Invariant

Archive batches admit only current binding/intent ownership under the group lock, retain newer row data on failure or cancellation, and cannot clear replacement overlays.

## Owning primitive or boundary

`state/ChatListArchiveActions.kt` and the native archive adapter in `state/ChatsController.kt`
