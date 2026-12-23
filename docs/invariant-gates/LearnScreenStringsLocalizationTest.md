# LearnScreenStringsLocalizationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/LearnScreenStringsLocalizationTest.kt)

## Invariant

Every shipped translation of a tour sentence keeps the English placeholders and the same number of `<b>` marked phrases, so the swipe instruction fills in and key words stay bold in every locale.

## Owning primitive or boundary

`res/values*/user_help_strings.xml` `learn_screen_*`
