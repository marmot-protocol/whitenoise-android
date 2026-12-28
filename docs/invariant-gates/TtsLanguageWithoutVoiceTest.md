# TtsLanguageWithoutVoiceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/TtsLanguageWithoutVoiceTest.kt)

## Invariant

Read aloud refuses the device language when the attached engine's voice catalogue, read as it connected, lists no voice for it: no consent prompt, no language change on the connection and no reconnect on repeated attempts, and the refusal names that language. Other languages keep the consent prompt.

## Owning primitive or boundary

`audio/tts/TtsEngineResolver.kt` discovery and the `state/AppReadAloud.kt` consent gate and start entry points
