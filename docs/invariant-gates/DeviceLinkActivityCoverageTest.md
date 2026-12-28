# DeviceLinkActivityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DeviceLinkActivityCoverageTest.kt)

## Invariant

Incoming activity uses only the passive MDK read on IO and filters account activity events off main.

## Owning primitive or boundary

`state/DeviceLinkActivity.kt`, `ui/devices/DeviceLinkActivityBinding.kt`
