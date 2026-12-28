# DisappearingLabelPluralCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/DisappearingLabelPluralCoverageTest.kt)

## Invariant

Every counted disappearing-timer unit renders through a plural resource in every locale, so a count of one reads singular and no plain-number duration string remains.

## Owning primitive or boundary

`DisappearingLabelSpec` and `disappearingMessagesLabel`
