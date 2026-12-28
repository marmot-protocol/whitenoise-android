# SpeechRegexCostCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/speech/SpeechRegexCostCoverageTest.kt)

## Invariant

Read Aloud's regular expressions, and the emoji shortcode scan the text file reader runs over a whole file, neither recurse once per repetition of their input nor copy the input once per match, so a long run in a message cannot exhaust the stack or the memory of the app while it prepares speech or opens a file. Two rules keep that true.

- No regular expression held by the speech package recurses once per repetition of its input. The JVM's regex engine recurses for every repetition of a group it may backtrack into, so a repeated group is possessive or fixed-width. Android's engine does not recurse, and reads long runs faster with possessive groups. The gate finds every static `Regex` and `Pattern` in the package by reflection and drives each over long runs of repeated separators on a small stack.
- Read Aloud and the emoji shortcode scan read text with `scanAll`, which uses one `Matcher` for the whole scan, never with Kotlin's `Regex.findAll`. `findAll` starts a new `Matcher` for each match, and on Android each one keeps a native copy of the whole input, so time and kept memory grew with the length times the match count. The JVM's `Matcher` shares its input, so no JVM test can see that cost, and the gate instead keeps the `audio/tts` sources and the `ui` speakable-text, passage and `EmojiShortcodes.kt` files off `findAll`.

[SpeechLongRunTest](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/speech/SpeechLongRunTest.kt) proves the first rule at the public entry points at the speakable-text cap, [TextMatchTest](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/speech/TextMatchTest.kt) proves `scanAll` finds what `findAll` finds, and [TtsQueuePreparationFallbackTest](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsQueuePreparationFallbackTest.kt) proves that any failure left in the pipeline reads plain text instead of escaping.

The gate does not bound time. A numeric rule that rejects a long run only at its end is still retried from each digit of the run, which costs time that grows with the square of the run's length.

## Owning primitive or boundary

`audio/tts/speech/` patterns and `scanAll`, with `TtsQueuePreparation.toQueuedMessage` as the boundary that contains failures
