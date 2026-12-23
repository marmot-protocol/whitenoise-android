# ConversationOpenBlankScreenCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationOpenBlankScreenCoverageTest.kt)

## Invariant

Opening a conversation whose current window handle already reports initialized read state seeds `visitStartRead` directly and skips `initializeChatReadState`; an uninitialized or legacy open runs single-flight `initializeReadState` asynchronously without blocking publish, readiness, or `isLoading = false` while gating visible reads behind pending initialization; the initial event-card pre-publish hold inspects and waits only on viewport-near rows in canonical MDK order (up to 16 rows around the opening anchor or canonical tail) with a tight `<= 250 ms` budget while off-screen cards warm in a replaceable background job; and `MarmotMaintenanceLifecycle` runs on `marmotTransferDispatcher` bidirectionally isolated from `marmotIoDispatcher`.

## Owning primitive or boundary

`state/ConversationControllerReadState.kt`, `state/ConversationControllerSubscriptions.kt`, `state/ConversationTimelineSession.kt`, `state/ConversationWindow.kt`, `state/ConversationInitialPresentationWarm.kt`, `state/ConversationControllerTimelinePage.kt`, `state/ConversationEventCardPresentation.kt`, and `state/AppState.kt` maintenance dispatcher wiring
