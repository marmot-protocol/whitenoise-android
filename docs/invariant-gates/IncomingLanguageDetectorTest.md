# IncomingLanguageDetectorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/IncomingLanguageDetectorTest.kt)

## Invariant

Incoming language detection ranks every bundled profile in the script, including source-only languages such as Nynorsk, and abstains on a close runner-up; the catalog offers Nynorsk as a source only, never as a reply target.

## Owning primitive or boundary

`translation/IncomingLanguageDetector.kt` and `res/raw/translation_language_profiles.gz`
