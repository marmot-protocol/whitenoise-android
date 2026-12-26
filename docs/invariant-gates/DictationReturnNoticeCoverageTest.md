# DictationReturnNoticeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeCoverageTest.kt)

## Invariant

A recording that failed while nobody could read a notice is mentioned once on the way back, unless the person lands in the chat that shows it. The screen they land on decides, never the one they left.

The gate launches the production Activity and comes back by every way there is: a plain return, an unlock, an App Lock that decides not to lock, a notification of the same or another chat and a notification of another profile. Each way ends in the recording's chat, in another chat or in the chat list, and a second return must stay quiet.

The notice speaks about the recording it names. When another dictation has lost its chat, a recording that waits elsewhere is still offered in its own chat.

## Owning primitive or boundary

`DictationLandingEffect` in the shell and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
