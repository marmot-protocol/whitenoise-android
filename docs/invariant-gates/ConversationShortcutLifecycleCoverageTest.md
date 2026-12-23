# ConversationShortcutLifecycleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationShortcutLifecycleCoverageTest.kt)

## Invariant

Shortcut, direct-share, and owned per-contact (`profile_messages_v1:`) and per-conversation (`:conv:`) notification channels are cleared for exactly the account leaving before the active account changes, that account's cards on shared channels are cancelled for each known conversation, the leaving account's channel capture is saved before native sign-out or wipe, and local conversation deletion removes that conversation's `:conv:` channels.

## Owning primitive or boundary

`state/AppState.kt`, `state/PinnedShortcutLifecycle.kt`, `notifications/LocalNotificationPresenter.kt`, `notifications/ConversationShortcuts.kt`, and `notifications/NotificationChannelCleanup.kt`
