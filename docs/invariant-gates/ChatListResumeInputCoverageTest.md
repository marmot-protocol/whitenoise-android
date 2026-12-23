# ChatListResumeInputCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListResumeInputCoverageTest.kt)

## Invariant

Chat-list changes composed in the first frame after returning from the background snap into place and leave row input open; later live reorders keep the #1828 motion gates.

## Owning primitive or boundary

`rememberChatListResumeBaseline` wiring in `ui/chats/ChatsScreen.kt`, `ChatListRowMotionDuration.kt` and `ChatListHeadReorderMotion.kt`; behaviour in `ChatListResumeBaselineTest`.
