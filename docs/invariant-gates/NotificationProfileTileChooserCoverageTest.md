# NotificationProfileTileChooserCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationProfileTileChooserCoverageTest.kt)

## Invariant

A Quick Settings tap during a cold start waits for the device's own emoji, so the first chooser shows readable profile names. Sign-in and App Lock are checked again after the wait, and the device lock for a tap made unlocked: a signed-out tile or one locked during the wait shows nothing, a tap through the unlock prompt still opens the chooser, App Lock still opens the app instead of the chooser, and closing Quick Settings, even as the load ends, drops the tap without a crash.

## Owning primitive or boundary

`notifications/NotificationProfileTileService.kt` `openChooser`
