# LocationLookupOwnershipCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/share/LocationLookupOwnershipCoverageTest.kt)

## Invariant

The location picker moves the map only through its newest lookup: a manual pan retires the outstanding lookup before recording the selection, and an explicit locate stops any fling or animation before starting, so a late fix never replaces a newer selection. Only a lookup that ended without a position reports it, a retired or replaced one stays silent.

## Owning primitive or boundary

`ui/conversation/share/LocationPickerScreen.kt` and `LocationLookupOwner.kt`
