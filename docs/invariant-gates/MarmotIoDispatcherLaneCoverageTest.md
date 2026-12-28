# MarmotIoDispatcherLaneCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/MarmotIoDispatcherLaneCoverageTest.kt)

## Invariant

`AppState` binds `marmotIoDispatcher`, `marmotTransferDispatcher`, and `notificationDispatcher` to bounded `limitedParallelism` lanes, so stalled MDK work cannot exhaust Android's shared IO pool. Long-lived stream `.next()` reads stay on their own raw `Dispatchers.IO` hops by design, so they never park a lane slot reserved for short calls. Lazy profile materialization holds a bounded semaphore permit, and bind requests group profiles only for rows in the retained chat-list window.

## Owning primitive or boundary

`state/MarmotDispatchers.kt`, `AppState.kt` dispatcher wiring, `ensureProfileMaterialized` in `state/AppProfilePresentations.kt` and `state/ChatsControllerGroupProfileRequests.kt`
