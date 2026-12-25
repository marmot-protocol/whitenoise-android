# AppReadAloudEngineRetryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppReadAloudEngineRetryTest.kt)

## Invariant

A failed speech engine search is not final, and Speak stays available while Android has an engine installed. Tapping Speak searches again after a failed search, and taps waiting during that search share its result. Automatic reads do not retry a failed search. While a language recheck is pending, any start still searches again, and waiting taps do not share a result.

## Owning primitive or boundary

`state/AppReadAloud.kt`, `state/AppReadAloudEngineSearch.kt` and `audio/tts/TtsEngineResolver.kt`
