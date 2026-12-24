# NotificationPreviewRestartTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationPreviewRestartTest.kt)

## Invariant

The blocked Mark read instruction survives a live card refresh and preview redaction, and a successor carries only the exact original message text in its history.

## Owning primitive or boundary

`NotificationMarkReadNotice.render`, `NotificationCardPublisher.existingConversationMessages`, and `notificationWithoutPreview`.
