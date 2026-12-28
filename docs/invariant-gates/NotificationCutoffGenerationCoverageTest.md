# NotificationCutoffGenerationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationCutoffGenerationCoverageTest.kt)

## Invariant

Conversation retirement checks for an accepted app write newer than its cutoff before trusting the opening-time tray listing, so a replacement registered after the dismissal began is never cancelled on a stale snapshot.

## Owning primitive or boundary

`notifications/ConversationNotificationRetirement.kt` `dismissDeterministicCard`
