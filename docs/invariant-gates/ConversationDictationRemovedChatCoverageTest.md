# ConversationDictationRemovedChatCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationRemovedChatCoverageTest.kt)

## Invariant

Dictated words that reached no draft outlive their chat only as text to read, copy and discard. Once the chat was removed, the person left it or their account is gone, nothing writes the words into a draft, sends them or records for that chat again.

The gate holds a table of every command and every event of the controller, for words that were meant for Paste and for Send, and says what each may do while the chat is there and after it is gone. It finds commands and events by reflection, so a new one fails until its author adds a row.

The same commands and events also run after the chat or account went away at every other stage: while the dictation listens, is pasted, sent or checked, waits as a recording or was set aside. Late answers are included, and none of them reaches the chat.

## Owning primitive or boundary

`draftTargetRemoved` with `completedTargetValidation` in `ConversationDictationControllerStartGate`, and `retryRefusal` in `ConversationDictationControllerRetry`
