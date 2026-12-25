# DictationStatusAnnouncementTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/DictationStatusAnnouncementTest.kt)

## Invariant

Exactly one polite live region carries a dictation status at a time. While dictation waits for a service, the disclosure or the microphone permission in its open chat, only the shell's control announces it, not the composer's commands beside it (`DictationShellAnnouncementTest`). The recovery control announces a failure when no banner is up, the banner announces a blocked Send in Chats and in the conversation, and the draft, transcript and recovery actions stay available throughout.

## Owning primitive or boundary

`ConversationDictationPersistentControl` in `ui/conversation/composer/ConversationDictationControls.kt`
