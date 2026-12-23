# ConversationDictationContinuousStreamingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationContinuousStreamingTest.kt)

## Invariant

Continuous live caller-audio streaming feeds unsealed PCM incrementally, preserves all captured bytes across pipe disconnects and retries, rotates cleanly at the 45–60 s segment boundaries without starving the 90 s buffer, blocks stale feeders from stealing replacement sealed claims, and settles sealed live-feed claims cleanly before stream adoption.

## Owning primitive or boundary

`audio/ConversationDictationAudioChunkBuffer.kt`, `audio/ConversationDictationCallerAudio.kt`, `audio/ConversationDictationCallerAudioStream.kt`, `audio/ConversationDictationContextEdges.kt`
