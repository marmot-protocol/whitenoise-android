# AgentTimelinePresentationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentTimelinePresentationTest.kt)

## Invariant

Agent status and visible agent rows share a decode for the same presentation input. Ordinary arrivals reuse the loaded agent snapshot, changed items decode individually, and deleted or evicted rows cannot leave a stale item.

## Owning primitive or boundary

`state/AgentTimelinePresentation.kt` and `core/agent/AgentItemReader.kt`
