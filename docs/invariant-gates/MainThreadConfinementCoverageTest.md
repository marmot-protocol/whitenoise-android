# MainThreadConfinementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MainThreadConfinementCoverageTest.kt)

## Invariant

Main-thread-confined caches are accessed only behind the guarded boundary, and slow work stays off main, including the plain-text reader preparing emoji, sentences and the slices of a long text and using a result only for its own inputs, and every conversation widget store access, which a refresh skips entirely with no placed widget or usable account, every `AppWidgetManager` Binder call of a refresh, which runs off Main and skips an unchanged widget's redraw, and composition reads of private contact details and profile alert choices, which use the committed snapshot instead of the lock writers hold across `commit()`.

## Owning primitive or boundary

Media LRU boundary in `state/AppState.kt`, `ui/conversation/messages/ReaderTextSelection.kt`, `ui/conversation/messages/ReaderPlainTextDocument.kt`, `widget/ConversationWidgetConfiguration.kt`, `widget/ConversationWidgets.kt` `refresh`, `state/ContactPictureStore.kt`, `state/CommittedContactDetails.kt`, `state/CommittedPreferenceSnapshot.kt`, `notifications/ProfileNotificationOverridePreferences.kt`
