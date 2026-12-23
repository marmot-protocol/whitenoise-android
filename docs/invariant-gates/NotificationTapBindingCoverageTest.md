# NotificationTapBindingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationTapBindingCoverageTest.kt)

## Invariant

A tap that is not signed (conversation shortcut, widget, card fallback, or a shortcut pinned before signing) opens its chat only when the stored owner of its token is the account the intent names, and otherwise falls back to a plain launch; signed taps keep their own account, chat, message and kind check. A widget tap made before the app runs waits for it to start and reads the widget's saved choice only then. Internal `MainActivity` actions (`OPEN_NOTIFICATION_PROFILE_CHOOSER`, `OPEN_APP_UPDATE`) require valid `NotificationTapTokens`, bare or malformed `OPEN_PINNED_CONVERSATION` intents are ignored without falling through to profile-link routing, and Direct Share `conversationShortcutId` values are keyed by an install-local HMAC-SHA256 secret.

## Owning primitive or boundary

`notifications/NotificationTarget.kt` `parse`, `notifications/NotificationTapTokens.kt` `isValidForTarget`, `notifications/NotificationProfileTileRoute.kt`, `updates/AppUpdateNotifier.kt`, `notifications/PinnedConversationNavigation.kt`, `notifications/ConversationShortcutKey.kt`, `MainActivityNotificationTarget.kt`, `widget/ConversationWidgetTapTarget.kt` `widgetTapIntent`, `widget/ConversationWidgetTapActivity.kt`
