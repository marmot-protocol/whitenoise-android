# PushWakeRecoveryStartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/PushWakeRecoveryStartTest.kt)

## Invariant

A launch into the main screen opens the push store for the interrupted-wake check only after its first frame, even though Android delivers the launch after the Application has started and however long that takes, and a widget tap handover or a configuration change does not release it early; a service, a receiver or any request to a provider another app can reach checks at once unless a launch already holds the check, any other screen checks when it leaves, and the check runs once per process.

## Owning primitive or boundary

`PushWakeRecoveryStart.kt`, `WhiteNoiseComponentFactory.kt`, `WhiteNoiseFileProvider.kt`, `NotificationToneProvider.kt` and their wiring in `WhiteNoiseApplication.kt` and the manifest
