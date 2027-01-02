# PickedContactScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/PickedContactScreenshotTest.kt)

## Invariant

In New Group, Add members and Share user, selecting by name preserves the query and the row position. Checking the first visible contact while browsing preserves the next row's offset. A contact picked by key stays visible once after search clears. The other checked row stays visible when the first is unchecked. Clearing a name search reveals pinned contacts at the top. Pinned contacts announce the live follow state.

## Owning primitive or boundary

`NewGroupRecipientContent.kt`, `NewGroupRecipientPickerScreen.kt`, `ContactPickerScreen.kt`, `PickerScrollAnchor.kt`, `GroupCreationPeople.kt`
