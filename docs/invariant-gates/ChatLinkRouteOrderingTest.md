# ChatLinkRouteOrderingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ChatLinkRouteOrderingTest.kt)

## Invariant

A chat link resolves in navigation order. A lookup, in-app or from another app, that finishes after a newer route or link was accepted drops its result, a newer route clears a pending account chooser, and only non-chat payloads replace the shell with the root loading screen.

## Owning primitive or boundary

`ui/ChatLinkRoute.kt` `InAppChatLinkLookups` and `ChatLinkChoiceSupersededEffect`, `ui/InboundLinkEffect.kt` `showsRootLoading`, `notifications/NotificationReplyDraft.kt` `routeGeneration`
