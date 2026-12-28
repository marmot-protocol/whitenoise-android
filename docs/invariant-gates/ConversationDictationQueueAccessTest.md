# ConversationDictationQueueAccessTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ConversationDictationQueueAccessTest.kt)

## Invariant

Dictate in a composer keeps queueing recordings while earlier dictations are transcribed, including in the chat whose recording is being transcribed, before and after promotion; a live recording keeps it closed, non-microphone toolbar actions stay usable during a dictation while VoiceNote, Camera and Translate stay locked out, and voice notes keep non-Paste actions locked.

## Owning primitive or boundary

`ui/conversation/composer/ConversationDictationQueueAccess.kt` and `ComposerToolbarBindings.usableDuringTransaction` in `ui/conversation/composer/ComposerConfiguredToolbar.kt`
