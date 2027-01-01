package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.whitenoise.android.media.UnverifiedForwardException
import dev.ipf.whitenoise.android.media.permitsInertReading
import dev.ipf.whitenoise.android.media.permitsPreview
import dev.ipf.whitenoise.android.media.requireForwardable
import dev.ipf.whitenoise.android.media.verifiedMime
import dev.ipf.whitenoise.android.state.verifiedTestPhoto
import dev.ipf.whitenoise.android.state.verifiedTestText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies that a sender's declaration alone cannot choose a decoder or the Android installer. */
class VerifiedAttachmentTest {
    /** Select the decoder family with the native byte kind, even under a generic declaration. */
    @Test
    fun genericDeclarationsDoNotAuthorizeUnrelatedDecoders() {
        val photo = verifiedTestPhoto().copy(declaredMediaType = GENERIC_BINARY_MIME)
        assertTrue(photo.permitsPreview("image/*"))
        assertFalse(photo.permitsPreview("text/plain"))
        assertFalse(photo.permitsPreview("video/*"))
        assertFalse(photo.permitsPreview("application/pdf"))
        assertEquals("image/png", photo.verifiedMime)
        val text = verifiedTestText("readme.txt")
        assertFalse(text.permitsPreview("image/*"))
        assertTrue(text.permitsPreview("text/plain"))
    }

    /** MDK names the container, not its tracks: an audio-only MP4 may reach an audio player, never an image decoder. */
    @Test
    fun mp4ContainersPermitAudioPlayback() {
        val voice = verifiedTestPhoto().copy(kind = AttachmentKindFfi.MP4, declaredMediaType = "audio/mp4")
        assertTrue(voice.permitsPreview("audio/*"))
        assertTrue(voice.permitsPreview("video/*"))
        assertFalse(voice.permitsPreview("image/*"))
        assertFalse(voice.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS).permitsPreview("audio/*"))
        assertFalse(voice.copy(kind = AttachmentKindFfi.M4A).permitsPreview("video/*"))
    }

    /** A mismatch is neither an image decoder input nor a valid file for opening or forwarding as claimed. */
    @Test
    fun mismatchedOrUnknownTypesCannotBeOpenedOrForwardedAsDeclared() {
        for (match in listOf(AttachmentDeclaredMatchFfi.DIFFERS, AttachmentDeclaredMatchFfi.UNRECOGNIZED)) {
            val mismatch = verifiedTestPhoto().copy(declaredMatch = match)
            assertFalse(mismatch.permitsPreview("image/png"))
            assertFalse(mismatch.canOpenDocument(requestedInstaller = false))
            assertThrows(UnverifiedForwardException::class.java) { mismatch.requireForwardable() }
        }
    }

    /** Only an explicit APK request with an APK byte signature can reach the existing install checks. */
    @Test
    fun installerRequiresBothTheExplicitRequestAndTheVerifiedKind() {
        val apk =
            verifiedTestPhoto().copy(
                kind = AttachmentKindFfi.APK,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                declaredMediaType = ANDROID_PACKAGE_MIME,
                fileName = "signed.apk",
            )
        assertTrue(apk.canOpenDocument(requestedInstaller = true))
        assertFalse(apk.canOpenDocument(requestedInstaller = false))
        assertFalse(apk.permitsPreview("image/png"))
        assertFalse(verifiedTestPhoto().canOpenDocument(requestedInstaller = true))
        for (other in listOf(AttachmentKindFfi.ZIP, AttachmentKindFfi.EXECUTABLE, AttachmentKindFfi.UNKNOWN)) {
            assertFalse(apk.copy(kind = other).canOpenDocument(requestedInstaller = true))
        }
    }

    /** Only the safe native document name selects an EPUB or Office viewer for verified ZIP content. */
    @Test
    fun zipDocumentsUseTheNativeExtensionWithoutUnpacking() {
        val doc = verifiedTestText("notes.docx").copy(kind = AttachmentKindFfi.ZIP)
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", doc.verifiedMime)
        assertEquals("application/epub+zip", doc.copy(fileName = "book.epub").verifiedMime)
        assertTrue(doc.canOpenDocument(requestedInstaller = false))
        assertEquals("application/zip", doc.copy(openClass = AttachmentOpenClassFfi.ARCHIVE).verifiedMime)
        val active = doc.copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
        assertEquals("application/zip", active.verifiedMime)
        assertFalse(active.canOpenDocument(requestedInstaller = false))
        assertThrows(UnverifiedForwardException::class.java) { active.requireForwardable() }
    }

    /** A document can be benign by signature while its extension or container still carries additional risk. */
    @Test
    fun activeContentAndArchivesNeverReachAnotherApp() {
        val text = verifiedTestText("readme.txt")
        assertTrue(text.canOpenDocument(requestedInstaller = false))
        for (risk in listOf(AttachmentOpenClassFfi.RUNS_CODE, AttachmentOpenClassFfi.ARCHIVE)) {
            val file = text.copy(openClass = risk)
            assertFalse(file.canOpenDocument(requestedInstaller = false))
        }
        assertFalse(text.copy(openClass = AttachmentOpenClassFfi.ARCHIVE).permitsPreview("text/plain"))
    }

    /** The in-app readers never run a file, so HTML and scripts stay readable there and nowhere else. */
    @Test
    fun verifiedActiveTextReachesOnlyTheInertReader() {
        val decoders = listOf("text/plain", "text/html", "text/vcard", "application/json", "application/pdf", "image/*")
        for (name in listOf("page.html", "setup.sh", "tool.py")) {
            val active = verifiedTestText(name).copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
            assertTrue(name, active.permitsInertReading)
            for (decoder in decoders) {
                assertFalse("$name as $decoder", active.permitsPreview(decoder))
            }
            assertFalse(name, active.canOpenDocument(requestedInstaller = false))
            assertThrows(UnverifiedForwardException::class.java) { active.requireForwardable() }
            for (match in listOf(AttachmentDeclaredMatchFfi.DIFFERS, AttachmentDeclaredMatchFfi.UNRECOGNIZED)) {
                assertFalse("$name $match", active.copy(declaredMatch = match).permitsInertReading)
            }
            // MarmotKit reports a script that starts with `#!` as EXECUTABLE, whatever type it declares.
            for (kind in listOf(AttachmentKindFfi.EXECUTABLE, AttachmentKindFfi.APK, AttachmentKindFfi.ZIP)) {
                assertFalse("$name $kind", active.copy(kind = kind).permitsInertReading)
            }
        }
    }
}
