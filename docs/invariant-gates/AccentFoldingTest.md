# AccentFoldingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/AccentFoldingTest.kt)

## Invariant

Name searches ignore accents in both the query and the name. Marks that change a word in scripts such as Hindi, Thai and Japanese are kept, and a query of accents alone matches nobody.

## Owning primitive or boundary

`withoutAccents` and `nameSearchNeedle` in `core/AccentFolding.kt`
