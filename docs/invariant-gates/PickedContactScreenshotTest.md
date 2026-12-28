# PickedContactScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/PickedContactScreenshotTest.kt)

## Invariant

In New Group and Share user, a contact picked by key stays visible once after search clears. The other checked row stays visible when the first is unchecked. Checked New Group contacts announce the live follow state.

## Owning primitive or boundary

`NewGroupRecipientContent.kt`, `NewGroupRecipientPickerScreen.kt`, `ContactPickerScreen.kt`, `GroupCreationPeople.kt`
