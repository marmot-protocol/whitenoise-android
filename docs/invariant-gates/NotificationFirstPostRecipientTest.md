# NotificationFirstPostRecipientTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/NotificationFirstPostRecipientTest.kt)

## Invariant

Group invites identify the receiving account when multiple accounts are signed in. Other notifications require multiple local members of the conversation before showing the recipient.

## Owning primitive or boundary

`state/NotificationFirstPostResolution.kt`
