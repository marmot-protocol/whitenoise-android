# ActivityHistoryOlderPagingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/ActivityHistoryOlderPagingTest.kt)

## Invariant

CON-113. Older in the Agent activity sheet reports the window's oldest row as the visible anchor before it pages, so a window opened at its row limit moves to older rows. It never anchors the newest row of a window that follows the latest. Every window that lands on the newest rows without following the latest returns the window to the latest, so the next live row joins it. That covers a Newer page whose answer arrives directly or late through the stream, and a recentered reopen. A return that ends after the sheet stopped installs nothing.

## Owning primitive or boundary

`ui/conversation/agent/AgentActivityHistory.kt` (`ActivityHistoryWindow`)
