# ExternalSignerDeviceLinkCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/ExternalSignerDeviceLinkCoverageTest.kt)

## Invariant

External-signer accounts link devices like local-key accounts: their link requests are watched, no linking code checks how the account signs, and the Amber login grant includes the kind 13 seal that wraps every link message.

## Owning primitive or boundary

`ui/devices/DeviceLinkRequestHost.kt`, `ui/devices/` linking files, `state/DeviceLink*.kt` and `amber/Nip55SignerProtocol.kt`
