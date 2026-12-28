# MarkdownReadAloudUpdateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MarkdownReadAloudUpdateCoverageTest.kt)

## Invariant

While a long Markdown attachment is read aloud, a spoken word asks and runs only the paragraphs whose highlight changes, also when the sentence moves on, and following still finds the new sentence in a paragraph that did not run again. Starting and stopping add, remove or swap no composition group in every paragraph.

## Owning primitive or boundary

`ui/MarkdownReadAloudUpdates.kt` highlight and sentence layout state used by `ui/MarkdownRenderer.kt` leaves, and the accessibility actions in `ui/MarkdownBodyTextHelpers.kt` and `ui/TtsSentenceAccessibility.kt`
