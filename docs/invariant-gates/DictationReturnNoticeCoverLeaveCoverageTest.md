# DictationReturnNoticeCoverLeaveCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeCoverLeaveCoverageTest.kt)

## Invariant

Leaving a recording's chat while a covering surface or message menu hides the Retry and Discard controls—or after only brief glances shorter than the seen threshold—keeps the waiting dictation notice unconsumed so it is emitted once on the next screen.

Sibling gates prove the rest of the dictation return notice invariant: [DictationReturnNoticeCoverageTest](DictationReturnNoticeCoverageTest.md), [DictationReturnNoticeCoverCloseCoverageTest](DictationReturnNoticeCoverCloseCoverageTest.md), [DictationReturnNoticeRoutingCoverageTest](DictationReturnNoticeRoutingCoverageTest.md), and [DictationRecoverySightCoverageTest](DictationRecoverySightCoverageTest.md).

## Owning primitive or boundary

`DictationLandingEffect` in the shell, `ComposerDictationRecovery` in the composer and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
