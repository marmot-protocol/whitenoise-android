# ConversationMentionJumpFirstFrameCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ConversationMentionJumpFirstFrameCoverageTest.kt)

## Invariant

A conversation whose entry row counts unread mentions shows a tappable jump-to-mention control before the timeline anchors; once anchored or paged, mention targeting and count reconciliation consume MDK's authoritative `ConversationMessageReferencesFfi.mentionsViewer` (including plain-text tag-only mentions), jump to the mention and retire it after reading; a chat or account without unread mentions shows none and clears the previous account's targets on switch.

## Owning primitive or boundary

`ConversationMentionJumpSeed` and `jumpTarget` in `ui/conversation/ConversationMentionJump.kt`, `timelineMessageMentionsSelf` in `ui/conversation/ConversationUnreadMentionJump.kt`, `ConversationWindowState.mentionsViewer` in `state/ConversationWindow.kt`, wired in `ui/conversation/ConversationScreen.kt`
