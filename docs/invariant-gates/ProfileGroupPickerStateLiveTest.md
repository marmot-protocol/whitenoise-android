# ProfileGroupPickerStateLiveTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileGroupPickerStateLiveTest.kt)

## Invariant

An open Add to groups picker follows group changes while the chat list is hidden. It leaves out a group while the current account activation has a pending invite for that person there, and offers it again when the invite fails or is cancelled.

## Owning primitive or boundary

`state/AppStateProfileGroups.kt` `profileAddableGroupsState` and `ui/profile/ProfileAccountWideGroupsHolder.kt` `rememberProfileGroupPickerState`
