# SettingsPerformanceHotPathCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SettingsPerformanceHotPathCoverageTest.kt)

## Invariant

Settings sub-screens read push capability and platform IPC off Main without `ON_RESUME` initial attach double-fires, project `TrustedPeople` entries independently of query typing with lazy `itemsIndexed` lists, load `KeyPackagesScreen` concurrently, coalesce initial relay health reads, precompute O(1) folder mute sets, reset auto-download rules in one bulk write, and draw QR codes from cached `moduleMatrix` paths without 900x900 pixel buffers.

## Owning primitive or boundary

`state/NotificationDeliveryControllerCapability.kt`, `ui/common/StatePage.kt`, `ui/settings/TrustedPeopleDialogs.kt`, `ui/settings/KeyPackagesScreen.kt`, `ui/settings/ChatFoldersScreen.kt`, `state/AppHostSettings.kt`, `ui/qr/QrCodeImage.kt`
