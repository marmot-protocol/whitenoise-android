# ConversationDictationSendRecallTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationSendRecallTest.kt)

## Invariant

Taking a dictated send back ends in exactly one result and never loses text: the original transcript or nothing joins the draft that was there before Send, without overwriting anything typed since.

## Owning primitive or boundary

`audio/ConversationDictationControllerSendRecall.kt` `cancelOrRecallSend`
