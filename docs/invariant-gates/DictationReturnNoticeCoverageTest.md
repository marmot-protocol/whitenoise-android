# DictationReturnNoticeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeCoverageTest.kt)

## Invariant

A recording that failed while nobody could read a notice is mentioned once on the way back, unless the person lands in the chat that shows it. The screen they land on decides, never the one they left. A recording counts as seen in its chat once its Retry and Discard have been in front of the person for a second, or ten seconds with a screen reader. While something covers them, the notice is neither shown nor used up, and a shorter look keeps it for the next screen. [DictationRecoverySightCoverageTest](DictationRecoverySightCoverageTest.md) holds the list of what can keep the card out of sight.

This gate launches the production Activity for plain returns, App Lock unlocks, App Lock delays that decide not to lock, and a lost other chat; each way ends in the recording's chat, in another chat, or in the chat list, and a second return stays quiet. Sibling gates split out the remaining cases so the suite parallelizes across unit-test shards: [DictationReturnNoticeRoutingCoverageTest](DictationReturnNoticeRoutingCoverageTest.md) covers notification taps and configuration/Activity changes, [DictationReturnNoticeCoverCloseCoverageTest](DictationReturnNoticeCoverCloseCoverageTest.md) covers uncovering surfaces over the chat and waiting for covering windows, and [DictationReturnNoticeCoverLeaveCoverageTest](DictationReturnNoticeCoverLeaveCoverageTest.md) covers leaving a covered or briefly glanced chat for another screen. All times run on the test clock, and `ConversationDictationRecoverySeenTest` checks them one by one.

The notice speaks about the recording it names. When another dictation has lost its chat, a recording that waits elsewhere is still offered in its own chat.

## Owning primitive or boundary

`DictationLandingEffect` in the shell, `ComposerDictationRecovery` in the composer and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
