# FloatingControlDiscTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/FloatingControlDiscTest.kt)

## Invariant

Floating list controls, including the chat list's scroll-to-top control, are exposed to accessibility services as buttons with a 48 dp target.

## Owning primitive or boundary

`ui/navigation/FloatingControlDisc.kt` and `ui/chats/ChatListPinnedBoundary.kt`
