# ReactionDetailsPopupPlacementTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/reactions/ReactionDetailsPopupPlacementTest.kt)

## Invariant

The reaction details popup aligns its logical start, end or center edge with the originating bubble or group activity in LTR and RTL, clamps safely inside narrow and two-pane bounds, stays compact at default scale while expanding smoothly for scaled text or long names, and clears system bars, wrapped reaction pills and the composer.

## Owning primitive or boundary

`ReactionDetailsPopupPositionProvider`, `reactionDetailsPopupX`, `reactionDetailsPopupY` and `reactionDetailsCardWidth` in `ui/conversation/reactions/ReactionDetailsPopupPositionProvider.kt`
