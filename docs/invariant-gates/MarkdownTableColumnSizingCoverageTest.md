# MarkdownTableColumnSizingCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/MarkdownTableColumnSizingCoverageTest.kt)

## Invariant

Markdown tables size columns from their visible cells' rendered text: short columns keep their width, wide ones take the rest, and the header and every row share one column model in message bubbles and readers; bounds stay inside narrow large RTL hosts, layout settles without oscillation, only the bounded window is measured and selection/speech receive reflowed geometry.

## Owning primitive or boundary

`ui/MarkdownTableLayout.kt` shared column allocation used by `ui/MarkdownRenderer.kt` tables
