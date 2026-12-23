# PublicSelectionCopyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/PublicSelectionCopyCoverageTest.kt)

## Invariant

Native text selection Copy of public text goes through the shared public copier: on Android 12 and earlier a successful toolbar Copy shows one app Copied notice, on Android 13 and later the app adds none, and every `SelectionContainer` beyond the listed legacy count per file is provided the copier's selection clipboard.

## Owning primitive or boundary

`ui/common/ClipboardCopier.kt` (`publicSelectionClipboard`, `SelectionCopyClipboard`)
