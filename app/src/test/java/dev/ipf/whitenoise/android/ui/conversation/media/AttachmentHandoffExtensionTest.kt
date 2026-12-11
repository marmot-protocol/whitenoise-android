package dev.ipf.whitenoise.android.ui.conversation.media

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The copy handed to another app is opened with the sender's declared type, and FileProvider reports a type from the
 * copy's extension. When the sender's file name and declared type name different known types, the copy must carry
 * the declared type's extension so both agree; otherwise an app that asks for the file's type is told something else.
 */
class AttachmentHandoffExtensionTest {
    @Test fun aNameThatDisagreesWithTheDeclaredTypeTakesTheDeclaredExtension() {
        assertEquals("png", handoff("invoice.pdf", "image/png"))
        assertEquals("pdf", handoff("photo.JPG", "application/pdf; charset=binary"))
    }

    @Test fun aNameThatAgreesWithTheDeclaredTypeKeepsItsOwnSpelling() {
        assertEquals("jpeg", handoff("photo.jpeg", "image/jpeg"))
        assertEquals("pdf", handoff("report.pdf", "application/pdf"))
    }

    @Test fun genericOrUnknownTypesKeepTheNamesExtension() {
        assertEquals("pdf", handoff("report.pdf", "application/octet-stream"))
        assertEquals("pdf", handoff("report.pdf", ""))
        assertEquals("pdf", handoff("report.pdf", "application/x-unlisted"))
        assertEquals("weird", handoff("notes.weird", "image/png"))
    }

    @Test fun aMissingNameExtensionFallsBackToTheDeclaredTypeThenBin() {
        assertEquals("png", handoff("README", "image/png"))
        assertEquals("bin", handoff("README", "application/x-unlisted"))
    }

    @Test fun packageAndActiveContentNamesKeepTheirStricterOwners() {
        // Dispatch routes these by name; inertDocumentExtension then neutralizes or keeps them.
        assertEquals("apk", handoff("wallet.apk", "image/png"))
        assertEquals("html", handoff("page.html", "image/png"))
    }

    @Test fun aNonPackageNameDeclaredAsAPackageTakesTheApkExtension() {
        // Dispatch launches these as Android packages, so FileProvider must report a package too.
        assertEquals("apk", handoff("photo.png", "application/vnd.android.package-archive"))
        assertEquals("apk", handoff("photo.png", "application/x-apk"))
    }

    private fun handoff(
        fileName: String,
        mediaType: String,
    ): String =
        documentHandoffExtension(
            fileName = fileName,
            mediaType = mediaType,
            extensionForMime = EXTENSIONS::get,
            mimeForExtension = { MIMES[it] },
        )

    private companion object {
        val EXTENSIONS =
            mapOf(
                "image/png" to "png",
                "image/jpeg" to "jpg",
                "application/pdf" to "pdf",
                "application/octet-stream" to "bin",
                "application/vnd.android.package-archive" to "apk",
                "text/html" to "html",
            )
        val MIMES =
            mapOf(
                "png" to "image/png",
                "jpg" to "image/jpeg",
                "jpeg" to "image/jpeg",
                "pdf" to "application/pdf",
                "apk" to "application/vnd.android.package-archive",
                "html" to "text/html",
            )
    }
}
