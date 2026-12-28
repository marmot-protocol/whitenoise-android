# OfflineSpeechPreferredWordsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/OfflineSpeechPreferredWordsTest.kt)

## Invariant

A chat's names reach only a session with the signer-verified offline provider that declares a positive limit. Other providers, provider windows, capability probes and readiness checks never carry them.

## Owning primitive or boundary

`audio/OfflineSpeechPreferredWords.kt` `withPreferredWords` and `audio/OfflineSpeechSession.kt`
