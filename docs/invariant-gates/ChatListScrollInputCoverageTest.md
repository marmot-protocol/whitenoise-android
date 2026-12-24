# ChatListScrollInputCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListScrollInputCoverageTest.kt)

## Invariant

The chat list keeps following the finger and still flings when its rows change during the gesture, and a press during that change opens no chat. A row swipe that the change cancels stays canceled until the finger lifts.

## Owning primitive or boundary

`Modifier.cancelPointersAcrossChatListMotion` in `ui/chats/ChatListRowMotionDuration.kt`, applied to the chat list in `ChatsScreen.kt` and to the folder page in `ChatFolderArrival.kt`. `ChatSwipeActions` refuses a canceled row swipe. Taps across a reorder are covered by `ChatListHeadReorderAnimationTest` and `ChatLongPressActionFlowTest`.
