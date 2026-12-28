# MarkdownLinkClassificationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/MarkdownLinkClassificationCoverageTest.kt)

## Invariant

Every production file that reads an MDK Markdown link, image or autolink has a recorded decision. Taps and fetches read the destination only through the classification-aware helpers, so a destination MDK labels `Dangerous`, `Sensitive` or with a kind that does not match its scheme stays visible but is never opened, previewed or fetched; files that only read labels never reach an opener or a fetch. `MarkdownLinkClassificationTest` owns the per-label behavior.

## Owning primitive or boundary

`ui/MarkdownLinkPolicy.kt` `markdownDestinationClassificationAllows`, `core/MarkdownWebDestination.kt` `webDestinationOrNull`
