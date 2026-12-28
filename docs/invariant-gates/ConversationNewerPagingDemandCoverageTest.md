# ConversationNewerPagingDemandCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationNewerPagingDemandCoverageTest.kt)

## Invariant

CON-003. The forward collector continues at a new raw edge after a suspended page. An in-flight or unmeasured viewport cannot repeat the same request, while a reader returning to the edge or a recovered guard can ask again. `ConversationBoundedScrollTest` mounts the reversed list and drives the real collector through pages of hidden rows.

## Owning primitive or boundary

`ui/conversation/ConversationPagingPrefetch.kt`, `ui/conversation/ConversationLatestWindowReturn.kt`
