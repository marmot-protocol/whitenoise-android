# PickerLaunchGuardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/PickerLaunchGuardCoverageTest.kt)

## Invariant

Every production launch of a photo picker, file picker or other activity-result contract handles a missing activity: it runs inside `launchOrElse` (or a helper built on it), a `runCatching`, a `try` that catches `ActivityNotFoundException` or a broader type, or a named wrapper whose own launch is guarded, with no lambda between the guard and the launch that could run after the guard returns. Permission-request contracts are exempt because the system always answers them.

## Owning primitive or boundary

`ui/common/ActivityResultLaunch.kt`
