# ConversationWidgetRefreshTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/widget/ConversationWidgetRefreshTest.kt)

## Invariant

A placed Conversations widget is drawn again whenever the application's language changes: after a choice in the app on Android 11 and 12, and when Android reports a new app or device language, however late that report comes after the choice. With no widget placed, a refresh looks up no accounts and reads no saved choice.

## Owning primitive or boundary

`widget/WidgetRefreshSignal.kt` `widgetRefreshSignals` and `notifications/NotificationLanguage.kt` `NotificationLanguage.locales`
