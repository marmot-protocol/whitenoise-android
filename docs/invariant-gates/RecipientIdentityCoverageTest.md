# RecipientIdentityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/newchat/RecipientIdentityCoverageTest.kt)

## Invariant

New message, People you follow, New group, Add members and Share user use the recipient’s account for the official badge. Picker profile actions resolve missing display keys through the account-aware presenter. Direct person rows outside these flows must declare a badge source or a reviewed exception. Share to and its account selector use the same rule for displaying a short key once.

## Owning primitive or boundary

`ui/chats/newchat/RecipientPersonRow.kt`, `personKeyPlacement` in `ui/chats/newchat/PersonRow.kt`
