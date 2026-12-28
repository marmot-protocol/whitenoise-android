# MarkdownCollapsedBudgetTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/MarkdownCollapsedBudgetTest.kt)

## Invariant

A mounted long Markdown bubble keeps the reader’s disclosure state when Show less removes that block from the preview and Read more restores it.

## Owning primitive or boundary

`ui/MarkdownBodyContext.kt` and `ui/MarkdownDetailsScaffold.kt` disclosure state
