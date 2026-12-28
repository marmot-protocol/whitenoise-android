# PlatformBackCallbackGateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/design/PlatformBackCallbackGateCoverageTest.kt)

## Invariant

The app's own `OnBackInvokedCallback`s are registered only from Android 14, where MainActivity's activity-level opt-in takes effect; below that, overlays close through `BackHandler`, so Android 13 never drops an overlay's Back.

## Owning primitive or boundary

`platformBackCallbacksEnabled()` and every `KeyboardSafePopupPlatformBackHandler`, `ComposerPlatformPreImeBackHandler`, `ShareChatPickerOverlayBackHandler` and `registerOnBackInvokedCallback` call
