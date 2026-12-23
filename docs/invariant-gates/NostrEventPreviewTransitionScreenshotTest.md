# NostrEventPreviewTransitionScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrEventPreviewTransitionScreenshotTest.kt)

## Invariant

Every card kind restored from a seeded resolver is complete on its first frame with no progress node, and refreshes keep card, message and following-row bounds identical across themes, font scale, width and direction.

## Owning primitive or boundary

`ui/conversation/nostr/NostrEventCards.kt` and `NostrEventPreviewText.kt` restored-card presentation
