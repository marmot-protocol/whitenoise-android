# GlobalSearchRecentStripTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchRecentStripTest.kt)

## Invariant

An off-window recent opens from one tap even when another chat changes the retained window during lookup. Removal during the lookup wins.

## Owning primitive or boundary

`ui/chats/GlobalSearchRecentStrip.kt`, `ui/chats/ChatListNavigation.kt`
