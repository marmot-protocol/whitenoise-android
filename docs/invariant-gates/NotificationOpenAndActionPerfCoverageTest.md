# NotificationOpenAndActionPerfCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationOpenAndActionPerfCoverageTest.kt)

## Invariant

Cross-account early-opened notification `ConversationController` instances and their scroll snapshots survive `chatsController()` owner replacement and that activation's single `mediaUploadSessionEpoch` bump via a one-shot handoff token, while other-account controllers and unrelated or subsequent media-session resets (including while pinned) clear controllers and pending capture files; eligible cold-start message notifications prefetch `chatListRow` beside `Marmot.start()`, consume it once through `loadNotificationChatListItem`/`preloadNotificationChatListItem`, and re-check runtime, generation, and account validity after awaiting so runtime replacement discards stale rows; warm notification quick actions return from `ensureNotificationActionRuntimeReady` without blocking on `refreshLocalNotificationSettings()` FFI; `NotificationReactionWorker` fallback cleanup checks once without sleeping when the card is already dismissed; `NotificationActionReceiver` validates HMAC tokens off Main under one shared broadcast deadline covering both validation and dispatch (finishing `PendingResult` once even when validation blocks past the deadline and preventing late dispatch) and Mark read dismisses only the acted-on card promptly after durable enqueue without disturbing other cards in the shade; and `PinnedConversationTokens.create` reuses one instance per `applicationContext` and key provider.

## Owning primitive or boundary

`ui/navigation/MainShellProcessState.kt`, `state/StartupChatListPrefetch.kt`, `state/AppStateBootstrapStartup.kt`, `state/NotificationOpenPriorityCoordinator.kt`, `notifications/NotificationAction.kt`, `notifications/NotificationActionReceiver.kt`, `notifications/NotificationMarkReadWorker.kt`, `notifications/NotificationReplyWorker.kt`, `notifications/NotificationReactionWorker.kt`, `notifications/PinnedConversationTokens.kt`
