# DialogSurfaceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/DialogSurfaceCoverageTest.kt)

## Invariant

Feature code reaches dialogs only through the shared dialog surface, never the raw alert dialog, and both raw dialog renderers cap their surface against the app window: at most 560 dp and 16 dp clear of each edge, never a second margin taken from a dialog window the platform already narrowed.

## Owning primitive or boundary

`ui/common/WhiteNoiseDialogs.kt` `WhiteNoiseAlertDialog` and `ui/common/DialogInputProtection.kt`
