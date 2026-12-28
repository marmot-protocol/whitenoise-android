# ForwardMessageSheetCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ForwardMessageSheetCoverageTest.kt)

## Invariant

Accepted forwards run in app scope. Picker state stays out of the saved-state bundle, and member previews use private nicknames.

## Owning primitive or boundary

`ui/conversation/messages/ForwardMessagePicker.kt`
