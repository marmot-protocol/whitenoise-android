# ChatFolderManageRouteTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderManageRouteTest.kt)

## Invariant

The Home folder manager handles system and toolbar Back through the same return route, preserving folder selection and membership. New and existing dirty editors keep their discard confirmation before returning to the manager.

## Owning primitive or boundary

`ui/settings/ChatFoldersScreen.kt` list Back ownership and `ui/chats/ChatsScreen.kt` manager route
