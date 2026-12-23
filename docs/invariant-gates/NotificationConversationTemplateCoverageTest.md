# NotificationConversationTemplateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationConversationTemplateCoverageTest.kt)

## Invariant

A message card is always Android's conversation template, for a group and a direct chat, including when a custom emoji is among the quick reactions: it carries no layout of the app's own, and its reactions are chips Android draws. Android treats a card as a conversation, with its picture, sender rows and Priority control, only in that template. Only the received-reaction card builds its own layout.

## Owning primitive or boundary

`notifications/NotificationInteractionFactory.addMessageActions`, `NotificationReactionChips.kt` `notificationReactionChipArtwork`, every source in `notifications/`
