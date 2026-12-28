# LocalHtmlContainmentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/LocalHtmlContainmentCoverageTest.kt)

## Invariant

Local HTML enters only a sanitized, network-denying WebView with confirmed external links and disposal.

## Owning primitive or boundary

`ui/conversation/media/LocalHtmlView.kt` and `DocumentAttachmentViewer.kt`
