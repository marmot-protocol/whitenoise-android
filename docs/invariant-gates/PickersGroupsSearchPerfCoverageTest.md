# PickersGroupsSearchPerfCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/PickersGroupsSearchPerfCoverageTest.kt)

## Invariant

Closed in-chat search early-returns before folder projections or profile subscriptions; open search defers member snapshot fan-out and filter projections until Chat/Sender filters need them and memoizes per-keystroke maps; Share and Forward pickers filter via HashSet in O(T), memoize decoded smart filters, stabilize data sources, and defer identity aliases until search is active; recipient search keeps produceState across keystrokes and ranks off-main; Friends on Marmot seeds warm ready counts and summarizes off-main; member CSV checks cached profiles before bounded concurrent fetches; Profile sheet and Group details defer sub-page pickers, skip non-admin membership controllers, and narrow profile-revision reads out of GroupDetailsScreen root (#5694).

## Owning primitive or boundary

`ui/conversation/ConversationSearchFilters.kt`, `ui/chats/GlobalSearchOptions.kt`, `ui/share/DestinationFolderFilterState.kt`, `ui/share/DestinationFolderFilters.kt`, `ui/share/ShareChatPickerDataSource.kt`, `ui/share/ShareChatPickerFullScreen.kt`, `ui/share/ShareAccountAliases.kt`, `ui/conversation/messages/ForwardMessagePicker.kt`, `ui/chats/newchat/RecipientUserSearch.kt`, `ui/chats/newchat/FriendsOnMarmotEntry.kt`, `ui/chats/newchat/FriendsOnMarmotDiscovery.kt`, `ui/profile/ProfileSheet.kt`, `ui/profile/ProfileSheetGroupPickers.kt`, `ui/profile/PersonGroupsMembershipContent.kt`, `ui/group/GroupDetailsScreen.kt`, `ui/group/GroupMemberListEntry.kt`
