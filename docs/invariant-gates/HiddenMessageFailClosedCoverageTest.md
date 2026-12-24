# HiddenMessageFailClosedCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HiddenMessageFailClosedCoverageTest.kt)

## Invariant

No production reader treats an unreadable "Delete for me" store as "nothing hidden": the fail-open `hiddenMessageIdsInGroup` accessor stays undeclared, the store's empty-on-failure reads stay inside `MessageHidePreferences.kt`, no caller empties the nullable answer, every reader of `hiddenMessageIdsInGroupOrNull` or `requireHiddenMessageIdsInGroup` is pinned so a new one is reviewed for its unreadable case, global search's recheck effect wakes on a recovered hide list, and every composed reader that withholds on an unreadable list (global search, in-chat search, the member-profile row) registers for recovery (#5909). `HiddenMessageStoreUnreadableTest` owns the withheld timeline, expiry of shown rows while unreadable, recovery after the first retry round and on a later successful read, the intact payload, when a store that stays shut asks for attention, and what clearing it reveals or keeps. `HiddenListNoticeScreenTest` owns the notice on the production screen in place of a loader or an empty state, no paging past withheld rows, and clearing from the notice. `GlobalSearchHideListRecoveryTest` owns a search left open on its own listing the match after a scheduled reread, query unchanged. `ProfileLastMessageHideListRecoveryTest` owns the profile row recovering from a lookup in flight. `NotificationCandidateGateTest` owns an unreadable list going through the candidate retry.

## Owning primitive or boundary

`state/AppStateHiddenMessages.kt` `hiddenMessageIdsInGroupOrNull`, `state/HiddenMessageStoreRecovery.kt`, `state/HiddenMessageStoreAttention.kt`, `state/MessageHidePreferences.kt`, `ui/conversation/HiddenListNotice.kt`, `ui/chats/GlobalSearchResultsSession.kt` `GlobalSearchResultsRecheckEffects`, `ui/conversation/ConversationSearchMatches.kt`, `ui/profile/ProfileLastMessageRefresh.kt`, `state/NotificationCandidateGate.kt`, `state/ConversationControllerProjection.kt`
