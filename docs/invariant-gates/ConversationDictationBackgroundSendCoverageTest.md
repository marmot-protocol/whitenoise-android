# ConversationDictationBackgroundSendCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationBackgroundSendCoverageTest.kt)

## Invariant

Send on the dictation card delivers a translated message once while its chat stays composed behind another app. A changed translation choice, App Lock, a restarted engine or a signed-out account sends nothing and keeps the words in the draft.

## Owning primitive or boundary

`prepareOutgoingTranslation` in `ConversationDictationControllerTranslation` with `ConversationDictationTranslationBinding.keeps`
