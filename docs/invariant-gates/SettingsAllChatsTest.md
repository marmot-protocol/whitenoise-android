# SettingsAllChatsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/SettingsAllChatsTest.kt)

## Invariant

The folder and notification profile pickers list chats and people from the active account's complete chat list, not only from the loaded chat-list window. The list is read only while a picker that needs it is open, and never from another account.

## Owning primitive or boundary

`ui/settings/SettingsAllChats.kt` `rememberAllAccountChats`
