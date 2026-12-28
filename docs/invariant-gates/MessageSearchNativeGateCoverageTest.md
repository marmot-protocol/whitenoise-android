# MessageSearchNativeGateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MessageSearchNativeGateCoverageTest.kt)

## Invariant

Global and in-conversation message-search native reads run one at a time under a shared gate that a cancelled scan holds until its uninterruptible native call returns, a search cancelled while queued never scans, and a conversation timeline open runs its bounded initial read under the gate, so no new scan starts during it and an open from search results never times out behind abandoned scans

## Owning primitive or boundary

`state/MessageSearchNativeGate.kt`, `state/ConversationTimelineSession.kt`, `ui/chats/GlobalSearchResultsSession.kt`, `ui/conversation/ConversationHistorySearch.kt`
