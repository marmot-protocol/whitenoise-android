# HiddenMessageFailClosedCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HiddenMessageFailClosedCoverageTest.kt)

## Invariant

No production reader treats an unreadable "Delete for me" store as "nothing hidden": the fail-open `hiddenMessageIdsInGroup` accessor stays undeclared, the store's empty-on-failure reads stay inside `MessageHidePreferences.kt`, no caller empties the nullable answer, every reader of `hiddenMessageIdsInGroupOrNull` or `requireHiddenMessageIdsInGroup` is pinned so a new one is reviewed for its unreadable case, and global search's recheck effect wakes on a recovered hide list (#5909). `HiddenMessageStoreUnreadableTest` owns the withheld timeline, its recovery after the first retry round and on a later successful read, and the intact payload. `GlobalSearchHideListRecoveryTest` owns a mounted search listing the match once the list recovers, query unchanged.

## Owning primitive or boundary

`state/AppStateHiddenMessages.kt` `hiddenMessageIdsInGroupOrNull`, `state/HiddenMessageStoreRecovery.kt`, `state/MessageHidePreferences.kt`, `ui/chats/GlobalSearchResultsSession.kt` `GlobalSearchResultsRecheckEffects`
