# MarkdownCodePathLayoutCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/MarkdownCodePathLayoutCoverageTest.kt)

## Invariant

Code source retains authored text/lines in a bounded horizontal viewport; Unicode, oversized components, prose exclusions, math sanitization and selection/speech hit geometry remain correct after scrolling.

## Owning primitive or boundary

`ui/MarkdownRenderer.kt` source treatment and reader layout consumers
