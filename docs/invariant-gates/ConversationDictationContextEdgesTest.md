# ConversationDictationContextEdgesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationContextEdgesTest.kt)

## Invariant

Only the offline service declaring the context-edges capability receives context. Each request it feeds carries exactly the declared leading and trailing context lengths, copied from the contiguous recognized span before it and the captured audio after it and zero-filled where none exists, so context never becomes request audio. A replay keeps the leading context its span was recognized with. A boundary waits for the declared trailing audio until capture finishes.

## Owning primitive or boundary

`audio/ConversationDictationContextEdges.kt`, `ConversationDictationAudioRequestLedger.edgeContext`, `ConversationDictationAudioChunkBuffer.poll` and the feeder in `ConversationDictationCallerAudioStream.kt`
