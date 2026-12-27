# ChatFolderCompleteSourceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatFolderCompleteSourceTest.kt)

## Invariant

A folder MarmotKit cannot query natively (people, participants, an advanced title, or past the query limits) reads the complete chat list while it is selected, so a match past the bounded windows loads whether the held rows match nothing or only some of the folder. Settings → Chat folders makes the list read every chat while it counts such a folder, and releases it on leaving. While the held rows may still be missing chats, the selected empty folder shows loading instead of claiming it is empty, its chip stays in the folder row, and Settings shows its count as a lower bound. Only a folder that asked for every chat waits on it, so a pending-send folder still hydrating never shows loading or asks Settings for every chat. [ChatFolderChipModelTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderChipModelTest.kt) also proves the chip rule, and [ChatFolderPartialCountTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/ChatFolderPartialCountTest.kt) proves which Settings counts are lower bounds, including a people folder whose held chats' members are still loading and a participants folder that cannot yet judge a direct chat whose counterpart is unresolved, while a chat placed in or out by hand never keeps a count a lower bound.

## Owning primitive or boundary

`state/ChatFolderCompleteSource.kt` `folderNeedsCompleteChatList`, `heldRowsPartial` and `heldRowsMayMissChats`, and `ChatFolderLiveSource.countDemand`, read by `ui/navigation/MainShellFolderEffects.kt`, `ui/chats/ChatsScreen.kt`, `ui/chats/ChatFolderChipModel.kt`, `ui/chats/ChatFolderCountReader.kt` and `ui/settings/ChatFolderCounts.kt`
