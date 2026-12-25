# OlderHistoryVisibleRowsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/OlderHistoryVisibleRowsTest.kt)

## Invariant

On the mounted conversation screen, while an automatic older page loads and the visible event cards refresh, every message being read keeps its place on each frame until the older messages have joined. Only the oldest loaded row may lose the day label above it. This holds for a reader partway through the loaded messages and for one waiting at the oldest of them.

## Owning primitive or boundary

The transcript list in `ui/conversation/ConversationScreen.kt` with `ui/conversation/ConversationPagingPrefetch.kt`
