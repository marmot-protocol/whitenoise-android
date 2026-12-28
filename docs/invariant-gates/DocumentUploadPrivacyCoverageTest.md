# DocumentUploadPrivacyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/DocumentUploadPrivacyCoverageTest.kt)

## Invariant

Every PDF attached through Files (fresh pick in memory or staged to a file, prepared draft or incoming share) reaches MDK without its document info, XMP or embedded photo metadata (including APP0/JFXX thumbnails, non-ICC APP2, non-Adobe APP14 and JPG0..13), including a page thumbnail's and an XMP stream that declares no type, and with its length unchanged, and a prepared draft is cleaned on a copy. A signed, encrypted or unsupported PDF is never uploaded until the person chooses to send it as it is, and then goes with its original bytes. The same original-byte guarantee applies to Keep metadata on supported PDFs and to non-PDF documents. A photo picked through Files keeps its name, and a HEIC or TIFF photo a provider reports as an opaque binary is decoded or refused rather than uploaded as a raw document. Outgoing `.m4a` voice notes are scrubbed of ISO BMFF timestamps and `moov/meta` before storage and MDK upload, failing closed on malformed input (#5133).

## Owning primitive or boundary

`media/pdf/PdfMetadataScrubber.kt`, `media/pdf/PdfJpegMetadata.kt`, `media/ImageContainerBytes.kt`, `audio/VoiceDraftStore.kt`, `ui/conversation/media/DocumentPdfMetadata.kt` and `ConversationMediaSender.kt`
