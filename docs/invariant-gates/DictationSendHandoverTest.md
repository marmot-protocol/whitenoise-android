# DictationSendHandoverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DictationSendHandoverTest.kt)

## Invariant

A dictated send can be pasted or cancelled wherever it waits before its handover, and then makes no MDK send call. The handover is the pending message in an open chat and the first MDK send call otherwise; from there on, including during retries, neither tap can hide, repeat or copy the message.

## Owning primitive or boundary

`audio/ConversationDictationCompletionDispatchOwner.kt` `beginDispatch` and `state/DetachedDictationAdmission.kt` `DetachedDictationHandover`
