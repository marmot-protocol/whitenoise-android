# MessageTranslationStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/MessageTranslationStateTest.kt)

## Invariant

Rows that scroll away cancel pending work and keep finished translations within the loaded conversation. Selected reply language survives scrolling and loaded-window changes. Offscreen edits, deletions and expirations retire stale results and selected reply language.

When paging evicts a row, a translated transcript and the reader's choice stay, within the same bounded cache, while its message can still exist outside the loaded rows and the transcript is still on the device. A message that is missing between the loaded rows or beyond an end without more history is gone, and so is its translation. A disappearing message's translation ends at its deadline wherever the row is, or with the row when no deadline is known. Typed text is not kept without its row, except a caption beside a translated transcript. [Paging coverage](../../app/src/test/java/dev/ipf/whitenoise/android/translation/TranscriptTranslationPagingTest.kt)

Automatic translation starts a message only when the cache can keep all its parts beside what is on screen or promised a place. Otherwise the message waits until room is freed. Each part is requested once and automatic work never replaces a translation on screen, so the requests come to an end however many parts are visible. [Capacity coverage](../../app/src/test/java/dev/ipf/whitenoise/android/translation/AutomaticTranslationCapacityTest.kt)

A full cache gives up a result off screen first, and another message's before one of the message being translated. A tap on Translate can also replace a result on screen, but never one of the tapped message. The selected reply suggests a language only when all its translated parts share it, on screen or not, including parts whose translation made room or was paged out. An edit, a removal, a deadline or a deleted transcript ends that evidence. The session's KDoc lists the rules, and one table walks them through scrolling, paging, a full cache and every way a message ends. [Rules table](../../app/src/test/java/dev/ipf/whitenoise/android/translation/TranslationSessionRulesTest.kt)

## Owning primitive or boundary

`translation/ConversationTranslationSession.kt` requests and reply evidence, `translation/RenditionCache.kt` results and their age, `translation/ReplyLanguageObservation.kt` observation, `translation/SeenMessage.kt` the place of a missing row
