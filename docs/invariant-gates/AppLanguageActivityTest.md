# AppLanguageActivityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppLanguageActivityTest.kt)

## Invariant

On Android 11 and 12, activities outside AppCompat that show text read it in the app's language. When no app language is chosen, those activities use the device's language. Every new activity that extends ComponentActivity directly must either extend AppLanguageActivity or be listed as showing no text.

## Owning primitive or boundary

`AppLanguageActivity` in `state/AppLanguageResources.kt`
