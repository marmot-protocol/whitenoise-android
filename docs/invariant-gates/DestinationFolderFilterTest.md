# DestinationFolderFilterTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/share/DestinationFolderFilterTest.kt)

## Invariant

When search or a folder hides a selected destination, Forward and Android Share reveal the selected chats before forwarding or opening share drafts. Review preserves the exact chosen chats and never commits. The first selection shows the Selected pill while the folder strip rests at its start, and never moves a strip the reader scrolled.

## Owning primitive or boundary

`ui/conversation/messages/ForwardMessagePicker.kt`, `ui/share/ShareChatPickerFullScreen.kt`, `ui/share/DestinationPickerConfirmButton.kt`, and `ui/share/DestinationFolderFilters.kt`
