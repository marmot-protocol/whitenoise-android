# ConversationDictationFinalTailCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationFinalTailCoverageTest.kt)

## Invariant

After Send or Paste, a final caller-audio chunk is released on an empty result only when capture confirms it silent, so recognized text is delivered; a possibly speech-bearing final chunk keeps the bounded retry and never sends the prefix alone. Audio focus loss lets an explicit Send or Paste finish but never sends after automatic silence completion. The provider boundary that must preserve a silent claim is tested by `ConversationDictationCallerAudioProviderTerminalTest`.

## Owning primitive or boundary

`audio/ConversationDictationController*.kt`
