# PendingDeviceRemovalAdviceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/PendingDeviceRemovalAdviceCoverageTest.kt)

## Invariant

A pending-link removal refusal gives the approving device’s recovery steps only when it is on the current roster and its removal is not pending, identifies this device by slot, and only explains the one-hour cleanup window when the link is recent. DeviceManagementContentTest exercises a native refusal with a removal-pending approver through the production dialog binding and checks dismissal. Repair asks users to try again later when the device group is busy.

## Owning primitive or boundary

`ui/devices/PendingDeviceRemovalDialog.kt`, `ui/devices/DeviceManagementBinding.kt`
