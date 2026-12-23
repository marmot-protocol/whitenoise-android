# EntityPickerSheetTerminalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/EntityPickerSheetTerminalTest.kt)

## Invariant

Full-row toggles preserve selection across search and ignore disabled rows. Single choice closes after accepting a selection. Done or Close retires row input while the sheet hides, including captured callbacks.

## Owning primitive or boundary

`ui/common/WhiteNoiseEntityPickerSheet.kt`
