# DictationReturnNoticeCoverCloseCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeCoverCloseCoverageTest.kt)

## Invariant

While a covering surface (window over the shell, page replacing the shell, page replacing the transcript, or bar replacing the composer) hides a chat's Retry and Discard recovery controls, a waiting dictation notice is neither shown nor consumed. Closing that cover over the recording's chat reveals the recovery controls without emitting a notice (and leaves later navigation quiet), while a notice due on another screen waits until a covering window closes so it is not spent underneath it.

Sibling gates prove the rest of the dictation return notice invariant: [DictationReturnNoticeCoverageTest](DictationReturnNoticeCoverageTest.md), [DictationReturnNoticeCoverLeaveCoverageTest](DictationReturnNoticeCoverLeaveCoverageTest.md), [DictationReturnNoticeRoutingCoverageTest](DictationReturnNoticeRoutingCoverageTest.md), and [DictationRecoverySightCoverageTest](DictationRecoverySightCoverageTest.md).

## Owning primitive or boundary

`DictationLandingEffect` in the shell, `ComposerDictationRecovery` in the composer and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
