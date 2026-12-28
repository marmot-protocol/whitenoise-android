# NewestEdgeWalkModelCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/NewestEdgeWalkModelCoverageTest.kt)

## Invariant

The walk to the newest edge follows every transition of its TLA+ model in [`formal/conversation-window`](../../formal/conversation-window/README.md): a page in flight is waited out a bounded number of times, a reader who took over gets no newly admitted page and no return that has not yet passed the guarded check, and a wanted walk whose returns are answered reports the newest edge only when it ends there. The model checker proves these properties within the stated bounds; this test replays each checked transition against the production walk and a real window guard, so a change to those functions that leaves the model fails here. A direct case pins the guarded return's own result. Paging and MDK are fakes that copy the in-flight check and guard use of `loadNewerPageInternal` and `awaitPageInFlight`.

## Owning primitive or boundary

`walkToNewestEdge` in `ui/conversation/NewestEdgeWalk.kt`, `loadConversationTimelineToNewest` in `ui/conversation/ConversationLogic.kt` and `returnToLatestUnderGuard` in `ui/conversation/NewestEdgeWalk.kt`
