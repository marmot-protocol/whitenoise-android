# DictationSendHandoverTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DictationSendHandoverTest.kt)

## Invariant

A dictated send can be pasted or cancelled wherever it waits before its handover, and then makes no MDK send call. The handover is the pending message in an open chat and the first MDK send call otherwise; from there on, including during retries, neither tap can hide, repeat or copy the message, and a refusal can only leave its delivery unknown. A dictated send never publishes as an edit of another message. It makes one timed MDK text send, and an open chat shows its message as pending first.

## Owning primitive or boundary

`audio/ConversationDictationCompletionDispatchOwner.kt` `beginDispatch` and `state/DetachedDictationAdmission.kt` `DetachedDictationHandover`
