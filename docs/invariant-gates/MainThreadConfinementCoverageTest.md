# MainThreadConfinementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MainThreadConfinementCoverageTest.kt)

## Invariant

Main-thread-confined caches are accessed only behind the guarded boundary, and slow work stays off main, including the plain-text reader preparing emoji, sentences and the slices of a long text and using a result only for its own inputs, and every conversation widget store access, which a refresh skips entirely with no placed widget or usable account, every `AppWidgetManager` Binder call of a refresh, which runs off Main and skips an unchanged widget's redraw, and composition reads of private contact details and profile alert choices, which use the committed snapshot instead of the lock writers hold across `commit()`, and the folder counts Settings and the chat-list chips show for folders MarmotKit has not answered, which a worker evaluates from the loaded rows. [ChatFolderCountThreadingTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderCountThreadingTest.kt) proves neither surface walks those rows on main, apart from a first page of at most 100 rows for a folder without a count yet or whose last count found no chat, or shows another account's, runtime's or filter's count, or requests profiles after an account switch, [ProfileRefreshOwnerTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/ProfileRefreshOwnerTest.kt) proves a queued lookup asks nothing for an account that is no longer active, and [LoadedFolderCountsTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/LoadedFolderCountsTest.kt) proves reuse and coalescing.

The test `firstWorkerResultKeepsNewerPageCountsVisible` delays both worker rounds and proves that the first worker result cannot lower the newer first-page count on either surface.

## Owning primitive or boundary

Media LRU boundary in `state/AppState.kt`, `ui/conversation/messages/ReaderTextSelection.kt`, `ui/conversation/messages/ReaderPlainTextDocument.kt`, `widget/ConversationWidgetConfiguration.kt`, `widget/ConversationWidgets.kt` `refresh`, `state/ContactPictureStore.kt`, `state/CommittedContactDetails.kt`, `state/CommittedPreferenceSnapshot.kt`, `notifications/ProfileNotificationOverridePreferences.kt`, `state/LoadedFolderCounts.kt`, `ui/chats/ChatFolderCountReader.kt`
