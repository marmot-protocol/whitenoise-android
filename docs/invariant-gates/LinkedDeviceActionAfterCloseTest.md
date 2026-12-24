# LinkedDeviceActionAfterCloseTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/LinkedDeviceActionAfterCloseTest.kt)

## Invariant

Renaming, changing, removing or repairing a linked device, and answering a sign-in, finishes after its page closes. If it fails then, or just before the page could show it, the app shows a notice. A page reopened during the action shows that it is running and can't start a second one.

## Owning primitive or boundary

`RetirableAccountOwner.outliveCaller` in `state/RetirableAccountOwner.kt`, and `rememberDeviceManagement` in `ui/devices/DeviceManagementBinding.kt`
