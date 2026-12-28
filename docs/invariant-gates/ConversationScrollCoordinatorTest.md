# ConversationScrollCoordinatorTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScrollCoordinatorTest.kt)

## Invariant

An interrupted search placement retries when foreground restoration finishes before the canceled command returns. A newer reading intent prevents the retry.

## Owning primitive or boundary

`placeSearchResultAcrossForegroundRestore` in `ui/conversation/ConversationSearchFocusPositioning.kt` and the coordinator's capture revision
