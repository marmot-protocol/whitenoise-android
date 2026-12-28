# ConversationHeaderShortcutCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationHeaderShortcutCoverageTest.kt)

## Invariant

Optional chat header shortcuts reuse the chat details mute control, mute duration host, search handler, member routes and per-chat read-aloud override, while disappearing-timer editing lives solely in Chat Info, so the two entry points cannot drift into separate commands.

## Owning primitive or boundary

`ui/group/ConversationMuteControl.kt` and `ui/group/DisappearingTimerEditor.kt`
