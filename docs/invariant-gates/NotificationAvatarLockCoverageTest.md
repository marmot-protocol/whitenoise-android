# NotificationAvatarLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationAvatarLockCoverageTest.kt)

## Invariant

Background and notification remote avatar pre-warming, late URL resolution, encrypted group Blossom downloads, chat-list notification pre-warming, and deferred profile-avatar pre-warming gate remote fetches on `!isNotificationDeviceLocked(context) && appLock.notificationActionsAllowed` (failing closed on cold start, missing `KeyguardManager`, and unreadable lock preferences, and re-checking `screenVisible`/`evaluationPending` coherently), never on `appLock.screenVisible` alone. Live lock checks run again after acquiring download permits in `AvatarImageLoader` and `GroupAvatarImageLoader` without recording a failure cooldown on denial, chat-list warming avoids per-row Main-thread Binder fan-out, private contact avatar handles strip embedded published HTTP(S) fallbacks when locked, already-cached local/URL/MDK-retained avatars (including cached group URL pictures without a bound chat list) still resolve while locked, and unlocked sessions continue fetching normally.

## Owning primitive or boundary

`state/NotificationAvatarLockPolicy.kt`, `state/AppLockController.kt`, `core/AvatarImageLoader.kt`, `core/GroupAvatarImageLoader.kt`, `state/NotificationFirstPostResolution.kt` `NotificationAvatarCoordinator`, `state/AppStateNotificationContent.kt` `latePictureLoader` and `encryptedGroupIdentityLoader`, `notifications/LocalNotificationPresenterEnrichment.kt` `resolveNotificationAvatarBitmap`, `state/ChatListPhotoThumbnailWarm.kt`, `state/ChatsControllerProjection.kt` `preWarmNotificationAvatars`, `state/AppProfilePresentationHost.kt`
