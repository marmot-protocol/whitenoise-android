# ConversationDictationSendLifetimeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationSendLifetimeCoverageTest.kt)

## Invariant

Admission expiry cancels one unhanded attempt; a visible pending send survives that deadline, while process cancellation and ordinary terminal failures remain effective. A blocked-send notice publishes at most once per Send gesture and reports whether publication succeeded.

## Owning primitive or boundary

`audio/ConversationDictationSendLifetime.kt` and `audio/ConversationDictationCompletionDispatchOwner.kt`
