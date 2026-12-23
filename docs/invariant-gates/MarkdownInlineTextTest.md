# MarkdownInlineTextTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/MarkdownInlineTextTest.kt)

## Invariant

Every labeled Markdown link confirms its destination unless its visible text is the exact ASCII `http(s)` URL being opened (no hidden/format chars, non-ASCII hosts, or labels over 512 chars); plain-word labels, shortened hosts, path/scheme/port mismatches, and `mailto:` all confirm first, while only canonicalized `http`, `https` and `mailto` destinations are openable.

## Owning primitive or boundary

`ui/MarkdownLinkSafety.kt` (`shouldConfirmMarkdownLink`) and `ui/MarkdownRenderer.kt`
