# ConversationDictationCallerAudioProviderTerminalTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationCallerAudioProviderTerminalTest.kt)

## Invariant

A real Android recognizer terminal closes the caller-audio feeder promptly. An empty first terminal during capture closure preserves a partially fed silent claim for the controller final-tail decision, including EPIPE after terminal registration. No partial transcript settles, duplicate terminals cannot replace the first, and speech-bearing input or later queued audio remains recoverable.

## Owning primitive or boundary

`audio/AndroidConversationDictationPlatformSession.kt`, `audio/ConversationDictationCallerAudioStream.kt` and `ConversationDictationFinalTailCoverageTest`
