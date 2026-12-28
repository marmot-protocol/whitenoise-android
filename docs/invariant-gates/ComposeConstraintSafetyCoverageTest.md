# ComposeConstraintSafetyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ComposeConstraintSafetyCoverageTest.kt)

## Invariant

Intrinsic dimensions are bounded before packing constraints, first-frame reply previews obey the text budget, and composer insets preserve infinity.

## Owning primitive or boundary

`ui/common/BoundedIntrinsicSize.kt`, `ReplyPreviewCard.kt`, and `ComposerDeferredPadding.kt`
