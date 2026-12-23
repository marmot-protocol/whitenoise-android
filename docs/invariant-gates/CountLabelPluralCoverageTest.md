# CountLabelPluralCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/CountLabelPluralCoverageTest.kt)

## Invariant

Every count-bearing label it lists (group and conversation member counts, chat departure, wipe outcomes, profile and share toasts, share preview and dictation silence) is a plural resource in every locale with that locale's CLDR categories, so English reads a count of one singular and Russian picks one, few or many by the last digits, 11–14 included.

## Owning primitive or boundary

`<plurals>` resources read with `pluralStringResource` or `AppText.Plural`
