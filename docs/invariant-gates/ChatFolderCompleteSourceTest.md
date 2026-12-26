# ChatFolderCompleteSourceTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatFolderCompleteSourceTest.kt)

## Invariant

A folder MarmotKit cannot query natively (people, participants, an advanced title, or past the query limits) reads the complete chat list while it is selected, so a match past the bounded windows loads whether the held rows match nothing or only some of the folder. Settings → Chat folders makes the list read every chat while it counts such a folder, and releases it on leaving. While the held rows may still be missing chats, the selected empty folder shows loading instead of claiming it is empty, its chip stays in the folder row, and Settings shows its count as a lower bound. [ChatFolderChipModelTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderChipModelTest.kt) also proves the chip rule.

## Owning primitive or boundary

`state/ChatFolderCompleteSource.kt` `folderNeedsCompleteChatList` and `heldRowsPartial`, and `ChatFolderLiveSource.countDemand`, read by `ui/navigation/MainShellFolderEffects.kt`, `ui/chats/ChatsScreen.kt`, `ui/chats/ChatFolderChipModel.kt` and `ui/settings/ChatFolderCounts.kt`
