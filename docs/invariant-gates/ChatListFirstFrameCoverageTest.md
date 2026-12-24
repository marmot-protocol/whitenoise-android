# ChatListFirstFrameCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ChatListFirstFrameCoverageTest.kt)

## Invariant

When the startup loading screen gives way to the chat list, the shell and its chat rows are built in two separate frames. The loading screen stays until both are ready, so bars and rows appear together. Other ways into the shell show their content in the first frame.

## Owning primitive or boundary

`ChatListFirstFrame` in `ui/navigation/ChatListFirstFrame.kt` holds the rows for one frame, and `PreparedChatListAvatarContent` in `ui/chats` leaves them out while they are held.
