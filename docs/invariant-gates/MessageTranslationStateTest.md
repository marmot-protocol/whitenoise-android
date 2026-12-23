# MessageTranslationStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/MessageTranslationStateTest.kt)

## Invariant

Rows that scroll away cancel pending work and keep finished translations within the loaded conversation. Selected reply language survives scrolling and loaded-window changes. Offscreen edits, deletions and expirations retire stale results and selected reply language.

## Owning primitive or boundary

`translation/ConversationTranslationSession.kt` requests, cache and reply evidence, `translation/ReplyLanguageObservation.kt` observation
