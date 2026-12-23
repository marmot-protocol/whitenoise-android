# AppStateSendLockCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppStateSendLockCoverageTest.kt)

## Invariant

Every AppState send path outside the conversation controller takes the send lock, notification actions (including dictation Send) stay blocked behind the app lock, and blocked DMs and pending invites gate timeline rows, controller outbound mutations, forward targets, and open composer pickers.

## Owning primitive or boundary

`state/AppState.kt`, `state/AppConversationDictation.kt`, `audio/ConversationDictationForegroundService.kt`, `ui/conversation/TimelineRow.kt`, `ui/conversation/ConversationScreen.kt`, `state/ConversationController*.kt`, `state/ChatsController.kt`
