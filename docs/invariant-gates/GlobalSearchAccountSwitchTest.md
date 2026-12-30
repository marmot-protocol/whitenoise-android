# GlobalSearchAccountSwitchTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchAccountSwitchTest.kt)

## Invariant

Account-wide search results and a search folder filter that matches titles ask for missing contact names only while the account they were started for is still active. When the account changes while a worker reads chat titles, no contact of the previous account is asked for, so none reaches the next account's relays. Without a switch, a missing name is still asked for.

## Owning primitive or boundary

`core/AccountChatTitles.kt` `requestMissingNames`, called after the titles are read by `rememberCompleteChatSearchSections` and `rememberGlobalSearchCompleteScope` in `ui/chats/GlobalSearchCompleteScope.kt`
