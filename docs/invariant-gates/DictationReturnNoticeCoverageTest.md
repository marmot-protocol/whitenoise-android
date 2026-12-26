# DictationReturnNoticeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/DictationReturnNoticeCoverageTest.kt)

## Invariant

A recording that failed while nobody could read a notice is mentioned once on the way back, unless the person lands in the chat that shows it. The screen they land on decides, never the one they left. A recording counts as seen in its chat once its Retry and Discard have been in front of the person for a second, or ten seconds with a screen reader. While something covers them, the notice is neither shown nor used up, and a shorter look keeps it for the next screen. [DictationRecoverySightCoverageTest](DictationRecoverySightCoverageTest.md) holds the list of what can keep the card out of sight.

The gate launches the production Activity and comes back by every way there is: a plain return, an unlock, an App Lock that decides not to lock, a notification of the same or another chat and a notification of another profile. Each way ends in the recording's chat, in another chat or in the chat list, and a second return must stay quiet. Turning the phone or changing the font size is not another way back. All times run on the test clock, and `ConversationDictationRecoverySeenTest` checks them one by one.

The chat is also covered by one of every kind of surface: a window over the shell, a menu that leaves the focus where it is, a page in place of the shell, a page in place of the transcript and a bar in place of the composer. Closing it shows the recording without a notice, and going on to another chat mentions it once. No list of surfaces has to be kept: a new page takes the composer out of the composition, a new window takes the focus, and a popup that leaves the focus suspends the keyboard shortcuts, as the shared popups do with `HardwareShortcutBlocker`.

The notice speaks about the recording it names. When another dictation has lost its chat, a recording that waits elsewhere is still offered in its own chat.

## Owning primitive or boundary

`DictationLandingEffect` in the shell, `ComposerDictationRecovery` in the composer and `mentionUnseenRecovery` in `ConversationDictationControllerRecovery`
