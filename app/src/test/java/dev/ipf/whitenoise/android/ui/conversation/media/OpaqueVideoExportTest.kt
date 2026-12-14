package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.state.verifiedTestText
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException

/** Android sends containers MDK cannot currently identify. Save them without letting a player decode them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpaqueVideoExportTest {
    private val context = RuntimeEnvironment.getApplication()
    private val reference = attachmentReference("sender.webm", "video/webm", "", "", "")
    private val verdict =
        verifiedTestText("clip.webm").copy(
            kind = AttachmentKindFfi.UNKNOWN,
            declaredMediaType = reference.mediaType,
            declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
        )

    /** No unknown container can enter playback or an external opener, even with a plausible sender label. */
    @Test
    fun webmIsNotAPreviewOrAnOpenableDocument() =
        runTest {
            val source = File.createTempFile("opaque", ".lease", context.cacheDir)
            source.writeBytes(byteArrayOf(42))
            val failure =
                runCatching {
                    materializeVideoAttachmentSource(context, "webm", 0, reference) {
                        AttachmentPlaintext.Lease(DiskByteCacheLease(source), verdict)
                    }
                }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(source.exists())
            assertFalse(verdict.canOpenDocument(requestedInstaller = false))
        }

    /** Save writes the complete file under MDK's name to Downloads, never Movies. */
    @Test
    fun opaqueVideoUsesGenericDownloadAndRefusesRiskyContent() =
        runTest {
            val input = File.createTempFile("inbound", ".lease", context.cacheDir)
            val output = File.createTempFile("download", ".bin", context.cacheDir)
            val provider = RecordingMediaProvider(output, context.contentResolver)
            ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
            try {
                input.writeBytes(byteArrayOf(1, 2, 3))
                val export = input.videoExport(reference, false) { verdict }
                assertTrue(saveVideoToGallery(context, export.file, export.fileName, export.mediaType) {})
                assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, provider.insertedCollection)
                val values = checkNotNull(provider.insertedValues)
                assertEquals("clip.webm", values.getAsString(MediaStore.Downloads.DISPLAY_NAME))
                assertEquals(GENERIC_BINARY_MIME, values.getAsString(MediaStore.Downloads.MIME_TYPE))
                assertArrayEquals(input.readBytes(), output.readBytes())
                val active = verdict.copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
                val refusal = runCatching { input.videoExport(reference, false) { active } }.exceptionOrNull()
                assertTrue(refusal is IOException)
            } finally {
                ShadowContentResolver.reset()
                input.delete()
                output.delete()
            }
        }
}
