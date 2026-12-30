# DictationReturnNoticeRoutingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeRoutingCoverageTest.kt)

## Invariant

On return via a message notification tap, the destination chat (including across profiles) decides whether a waiting dictation notice is emitted once or suppressed, never the screen that was open before. Activity configuration changes (rotation) and Activity recreation neither repeat a shown notice nor lose an unseen one.

Sibling gates prove the rest of the dictation return notice invariant: [DictationReturnNoticeCoverageTest](DictationReturnNoticeCoverageTest.md), [DictationReturnNoticeCoverCloseCoverageTest](DictationReturnNoticeCoverCloseCoverageTest.md), [DictationReturnNoticeCoverLeaveCoverageTest](DictationReturnNoticeCoverLeaveCoverageTest.md), and [DictationRecoverySightCoverageTest](DictationRecoverySightCoverageTest.md).

## Owning primitive or boundary

`DictationLandingEffect` in the shell, `ComposerDictationRecovery` in the composer and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
