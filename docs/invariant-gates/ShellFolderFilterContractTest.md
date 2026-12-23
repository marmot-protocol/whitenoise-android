# ShellFolderFilterContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellFolderFilterContractTest.kt)

## Invariant

The selected chat-list folder survives opening and closing a conversation and is cleared by deleting that folder or by an account switch, including for a built-in folder both accounts have. The All chip clearing it is owned by `ChatFolderPillsBehaviorTest`.

## Owning primitive or boundary

`ui/navigation/MainShell.kt` folder-filter state and the deleted-folder effect in `ui/chats/ChatsScreen.kt`
