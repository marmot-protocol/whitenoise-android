# ChatListFolderSwitchRowMotionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatListFolderSwitchRowMotionCoverageTest.kt)

## Invariant

Chat rows and the pinned boundary snap instead of running placement or fade animations while a folder slide is in flight, driven by the same transition state that draws the slide.

## Owning primitive or boundary

`ui/chats/ChatsScreen.kt` `folderTransition` row inputs
