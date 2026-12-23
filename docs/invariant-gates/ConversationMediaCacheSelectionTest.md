# ConversationMediaCacheSelectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMediaCacheSelectionTest.kt)

## Invariant

The message menu, selection bar and both viewer entry points explain a missing album download. The viewer shows the reason on tap. Only the current page and account can open the picker for the complete album, and eviction revokes eligibility.

## Owning primitive or boundary

`MessageActionMenu`, `MessageSelectionBottomBar` and `rememberMediaViewerForwardActions`
