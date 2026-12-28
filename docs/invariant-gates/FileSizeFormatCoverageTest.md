# FileSizeFormatCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/FileSizeFormatCoverageTest.kt)

## Invariant

No UI source spells a file-size unit (`MB`, `KB`, `$bytes B` and the like) in a string literal, so every size label comes from a locale-aware formatter and reads in the UI language rather than in English.

## Owning primitive or boundary

String literals under `ui/`
