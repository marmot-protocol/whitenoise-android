# ConversationMentionNavigationUiTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationMentionNavigationUiTest.kt)

## Invariant

An unread-mention jump reaches the oldest unread mention's reading top — below the active top transcript fade with its spacing gap when the viewport has room, keeping natural tail spacing when already clear of the fade and composer, and clamping cleanly at constrained or oldest boundaries without adding blank history — on its first displayed frame in a real reversed list without animating across intervening rows.

## Owning primitive or boundary

`ConversationMentionNavigation.kt`, `ConversationReadingStartNavigation.kt`, `TranscriptEdgeFade.kt`, and `ConversationScrollCoordinator`
