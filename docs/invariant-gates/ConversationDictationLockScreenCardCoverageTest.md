# ConversationDictationLockScreenCardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationLockScreenCardCoverageTest.kt)

## Invariant

With Android's default settings the dictation card is shown while the phone is locked, and it makes no sound or vibration. A choice someone made for the earlier dictation channel, such as turning it off, survives the update, and the keep-connected card stays on its own quiet channel.

## Owning primitive or boundary

`ensureConversationDictationChannel`
