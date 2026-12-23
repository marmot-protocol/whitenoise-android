# NotificationSettingsLaunchCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationSettingsLaunchCoverageTest.kt)

## Invariant

Android notification settings pages open through `launchNotificationSettingsIntent`, which catches a missing handler, falls back to the app's details page and shows the unavailable notice; the Notifications screen's links and a saved profile override use it, so neither can crash or report a successful save as failed. No other production file both names a notification-settings intent and starts an activity, apart from the dictation notice's pinned guarded launch.

## Owning primitive or boundary

`notifications/ConversationNotificationSettingsLauncher.kt` `launchNotificationSettingsIntent`, `ui/settings/NotificationsScreen.kt` `openAppNotificationSettings` and `ui/profile/ProfileNotificationOverrideController.kt` `openSavedChannelSettings`
