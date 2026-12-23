# ProfileSanitizerTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/ProfileSanitizerTest.kt)

## Invariant

Single-line names drop zero-width, combining-abuse and blank-looking characters (Hangul fillers, braille blank), and a name left empty is treated as unnamed so every surface falls back to the npub label. Fully qualified emoji survive name normalization. Message text keeps the characters that are legitimate in Korean and braille content.

## Owning primitive or boundary

`ProfileSanitizer.displayName`
