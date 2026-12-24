# ManageStorageHiddenPageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/ManageStorageHiddenPageTest.kt)

## Invariant

Manage storage repeats its storage reads only while its page is on screen. Showing the page again during a move reads once at once, and an action started before hiding still finishes.

## Owning primitive or boundary

`ManageStorageController.setVisible` in `state/ManageStorageController.kt`, called by `StorageVisibilityEffect` in `ui/settings/ManageStorageScreen.kt`
