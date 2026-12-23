# InboundLinkCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/InboundLinkCoverageTest.kt)

## Invariant

Unsupported inbound links are consumed once, clear the loading surface and show a notice. A chat link delivered again while its first lookup runs still opens the chat, and an account chooser keeps the chat behind it unread until it closes. A chat link held only by an inactive account, whether from another app or tapped in a message, shows the chooser instead of switching.

## Owning primitive or boundary

`ui/InboundLinkEffect.kt`, `ui/ChatLinkRoute.kt` `rootInAppLinkHandler` and `chatLinkOutcome`, `ui/WhiteNoiseApp.kt` `chatLinkReadsHeld`
