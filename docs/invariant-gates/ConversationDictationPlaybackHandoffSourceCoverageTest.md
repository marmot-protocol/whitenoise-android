# ConversationDictationPlaybackHandoffSourceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ConversationDictationPlaybackHandoffSourceCoverageTest.kt)

## Invariant

AppState wires dictation's paired capture callbacks, app-lock draft gate and foreground resume. The handoff's pause, focus and resume order is owned by `ConversationDictationPlaybackHandoffTest`, and the voice resume guard by `VoicePlaybackDictationResumeTest`.

## Owning primitive or boundary

`state/AppState.kt` and `state/AppConversationDictation.kt`
