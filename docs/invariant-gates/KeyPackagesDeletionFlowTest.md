# KeyPackagesDeletionFlowTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/KeyPackagesDeletionFlowTest.kt)

## Invariant

A confirmed KeyPackage deletion outlives the Key packages screen during its address lookups and its relay publish, reports a failure after the screen is gone, shows as running however far the list is scrolled and on return without a second start, refreshes only its own account's list, and is not undone by a refresh that began before it.

## Owning primitive or boundary

`ui/settings/KeyPackagesScreen.kt` and `KeyPackageDeletionState.kt`
