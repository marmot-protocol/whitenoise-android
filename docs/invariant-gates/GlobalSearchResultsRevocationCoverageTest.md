# GlobalSearchResultsRevocationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchResultsRevocationCoverageTest.kt)

## Invariant

A loaded message result that expires, is removed, deleted or locally hidden leaves the results and never returns, wherever it sits; rechecks stay bounded per pass and chain until every loaded row was covered.

## Owning primitive or boundary

`ui/chats/GlobalSearchResults.kt`, `ui/chats/GlobalSearchResultsController.kt` and `ui/chats/GlobalSearchResultsSession.kt`
