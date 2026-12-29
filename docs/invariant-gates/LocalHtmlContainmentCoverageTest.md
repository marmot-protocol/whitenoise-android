# LocalHtmlContainmentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/LocalHtmlContainmentCoverageTest.kt)

## Invariant

Local HTML enters only a sanitized, network-denying WebView with confirmed external links and disposal.
Received HTML and scripts are read only through the inert in-app reader, never handed to another decoder.

## Owning primitive or boundary

`ui/conversation/media/LocalHtmlView.kt` and `DocumentAttachmentViewer.kt`,
`ui/conversation/media/MediaFileAccess.kt` (`readForTextReader`) and `media/VerifiedAttachment.kt`
(`permitsInertReading` grants the read, `permitsPreview` refuses active text for every type)
