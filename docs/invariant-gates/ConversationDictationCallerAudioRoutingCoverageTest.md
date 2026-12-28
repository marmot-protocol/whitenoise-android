# ConversationDictationCallerAudioRoutingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationCallerAudioRoutingCoverageTest.kt)

## Invariant

Caller-audio policy permits continuous capture for supported selected services and retains native capture for unknown services; queued PCM and playback interruption survive controller decoding. Built-in caller-audio compatibility requires a verified offline distribution. A provider that records on its own screen pauses nothing through White Noise, with Pause other audio on or off.

## Owning primitive or boundary

`audio/ConversationDictationCallerAudioSupport.kt` and `audio/ConversationDictationController*.kt`
