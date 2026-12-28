# NotificationLanguageCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationLanguageCoverageTest.kt)

## Invariant

Notifications and the category names Android stores for them follow the language used in the app. A language change renames every existing category that is not named after a chat or person, keeps its id and the user's own importance, sound, vibration and badge choices, and creates no category. On Android 11 and 12 the application and its foreground services read text in the app's language, with the device's languages as fallbacks. A new file that creates a category must be added to the renaming or listed as named after a chat or person.

## Owning primitive or boundary

`notifications/NotificationLanguage.kt` `renameNotificationChannels` and `state/AppLanguageResources.kt` `AppLanguageResources`
