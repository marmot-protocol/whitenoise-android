# TextReaderFirstLayoutCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/TextReaderFirstLayoutCoverageTest.kt)

## Invariant

The first frame of an opened plain-text file measures the same bounded amount of text however long the file is, including one very long line, and each later frame adds one bounded slice until the whole file can be reached.

## Owning primitive or boundary

`ui/conversation/messages/ReaderPlainTextDocument.kt` slice growth and `ui/conversation/messages/ReaderTextSlices.kt` slice length
