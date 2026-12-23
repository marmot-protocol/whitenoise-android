# ConversationDictationCallerAudioRoutingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationCallerAudioRoutingCoverageTest.kt)

## Invariant

Caller-audio policy permits continuous capture for supported selected services and retains native capture for unknown services; queued PCM and playback interruption survive controller decoding. Built-in caller-audio compatibility requires a verified offline distribution.

## Owning primitive or boundary

`audio/ConversationDictationCallerAudioSupport.kt` and `audio/ConversationDictationController*.kt`
