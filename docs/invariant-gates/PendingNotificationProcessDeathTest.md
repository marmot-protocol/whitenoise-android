# PendingNotificationProcessDeathTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/PendingNotificationProcessDeathTest.kt)

## Invariant

A notification tap delivered after launch survives process death while its chat is still waiting to open. The saved state carries the destination without unfinished reply text, and a handled tap cannot reopen its chat.

## Owning primitive or boundary

`MainActivity` and `NotificationInboundState`
