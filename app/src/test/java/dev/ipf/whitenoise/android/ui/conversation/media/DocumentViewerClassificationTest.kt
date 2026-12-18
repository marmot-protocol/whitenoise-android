package dev.ipf.whitenoise.android.ui.conversation.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class DocumentViewerClassificationTest {
    @Test fun explicitTypesPrecedeExtensions() {
        assertEquals(DocumentAttachmentKind.Pdf, documentAttachmentKind("Application/PDF; x=y", "report.html"))
        assertEquals(DocumentAttachmentKind.Html, documentAttachmentKind("application/xhtml+xml", "report.pdf"))
    }

    @Test fun extensionsOverrideGenericAndMisleadingFamilies() {
        for (mime in listOf("", "application/octet-stream", "image/jpeg", "audio/mp3", "video/mp4")) {
            assertEquals(DocumentAttachmentKind.Pdf, documentAttachmentKind(mime, "Report.PDF"))
            for (extension in listOf(
                "htm",
                "html",
                "xhtml",
            )) {
                assertEquals(DocumentAttachmentKind.Html, documentAttachmentKind(mime, "report.$extension"))
            }
        }
    }

    @Test fun excludedFormatsAndPackagesRetainTheirOwners() {
        for (ext in listOf(
            "apk",
            "apks",
            "xapk",
            "apkm",
            "a\u200Bpk",
            "svg",
            "xml",
            "js",
            "mhtml",
            "shtml",
            "xht",
        )) {
            assertNull(documentAttachmentKind("application/pdf", "file.$ext"))
        }
        for (mime in listOf(
            "image/svg+xml",
            "application/xml",
            "application/rss+xml",
            "application/vnd.android.package-archive",
            "application/x-apk",
            "application/apk",
            "application/vnd.android.package",
            "message/rfc822",
        )) {
            assertNull(documentAttachmentKind(mime, "file.html"))
        }
        assertNull(documentAttachmentKind("text/plain", "report.txt"))
    }

    /** Every shared APK MIME alias and split-APK bundle extension agrees across all package classifiers. */
    @Test fun sharedApkMimeAliasesAndSplitExtensionsAgreeAcrossClassifiers() {
        ANDROID_PACKAGE_MIMES.forEach { alias ->
            assertNull(alias, documentAttachmentKind(alias, "report.html"))
            assertNull(alias, documentAttachmentKind(alias, "report.pdf"))
            assertTrue(alias, isAndroidPackageOpenCandidate(alias, "payload.bin"))
            assertEquals(alias, "bin", inertDocumentExtension("pdf", alias, selfUpdateEnabled = false))
        }
        SPLIT_ANDROID_PACKAGE_EXTENSIONS.forEach { ext ->
            val fileName = "bundle.$ext"
            assertNull(ext, documentAttachmentKind("application/pdf", fileName))
            assertNull(ext, documentAttachmentKind("text/html", fileName))
            assertTrue(ext, isAndroidPackageOpenCandidate("application/zip", fileName))
            assertTrue(ext, isSplitAndroidPackageFileName(fileName))
            assertEquals(ext, "bin", inertDocumentExtension(ext, "application/zip", selfUpdateEnabled = false))
            assertEquals(ext, "bin", inertDocumentExtension(ext, "application/zip", selfUpdateEnabled = true))
            assertEquals(
                ext,
                AttachmentOpenClassification.UnsupportedAndroidPackage,
                classifyAttachmentOpen("application/zip", fileName) { true },
            )
        }
    }

    @Test
    fun concreteTypesSurviveWithoutAnExtensionAllowlist() {
        val types =
            listOf(
                "text/plain",
                "application/pdf",
                "application/zip",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "audio/ogg",
                "video/mp4",
                "application/octet-stream",
            )
        types.forEach { type -> assertEquals(type, normalizeDocumentMime(type)) }
        assertEquals("application/pdf", normalizeDocumentMime(" Application/PDF; charset=binary "))
    }

    @Test
    fun absentWildcardAndMalformedTypesUseOpaqueBinaryMetadata() {
        listOf(null, "", "*/*", "image/", "application/pdf/extra", "text/plain\napplication/x-msdownload")
            .forEach { type -> assertEquals("application/octet-stream", normalizeDocumentMime(type)) }
    }

    @Test
    fun safeNameIsIndependentOfMimeAndNeverInfersExecutableType() {
        assertEquals("invoice.exe", safeDocumentDisplayName("../invoice.exe"))
        assertEquals("file", safeDocumentDisplayName("../.."))
        assertEquals("file", safeDocumentDisplayName(null))
        assertEquals("report.pdf", safeDocumentDisplayName("C:\\tmp\\report.pdf"))
        assertEquals("application/octet-stream", normalizeDocumentMime(null))
    }

    @Test
    fun boundedReadPreservesAnyNonemptyFileBytes() {
        val bytes = byteArrayOf(0, 1, -1, 0, 42)
        val result = readBoundedDocument(bytes.size) { ByteArrayInputStream(bytes) }
        assertArrayEquals(bytes, (result as BoundedDocumentRead.Success).bytes)
    }

    @Test
    fun boundedReadDistinguishesEmptyUnreadableAndOversized() {
        assertEquals(BoundedDocumentRead.Empty, readBoundedDocument(8) { ByteArrayInputStream(byteArrayOf()) })
        assertEquals(BoundedDocumentRead.Unreadable, readBoundedDocument(8) { null })
        assertEquals(
            BoundedDocumentRead.Unreadable,
            readBoundedDocument(8) { throw IOException("provider failed") },
        )
        assertEquals(BoundedDocumentRead.TooLarge, readBoundedDocument(8) { ByteArrayInputStream(ByteArray(9)) })
    }
}
