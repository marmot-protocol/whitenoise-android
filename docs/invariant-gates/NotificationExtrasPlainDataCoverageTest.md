# NotificationExtrasPlainDataCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationExtrasPlainDataCoverageTest.kt)

## Invariant

A posted card's `Notification.extras` holds no `RemoteViews`, at first post, on a rewrite and after a card from the build that kept drawn reaction rows in extras is written again. Android reads every extras value on its own when it removes a card, and a nested `RemoteViews` read that way crashed `system_server` (#4253). Custom-emoji quick-reaction cards still draw their chips, as actions Android draws.

## Owning primitive or boundary

`notifications/NotificationInteractionFactory.addMessageActions`, `NotificationLegacyReactionRail.kt` `withoutLegacyReactionRail`
