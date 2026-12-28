# FloatingDictationBottomObstacleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/FloatingDictationBottomObstacleCoverageTest.kt)

## Invariant

Production footer registration, disposal and constrained-height shared scrolling keep dictation and actions reachable. A standalone Share-style action leaves the screen background visible around the button.

## Owning primitive or boundary

`ui/navigation/FloatingDictationAnchor.kt`, `ui/settings/SettingsLayout.kt`, `ui/common/WhiteNoiseSelection.kt`
