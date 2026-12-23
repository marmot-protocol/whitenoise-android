package dev.ipf.whitenoise.android.media.editor

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.EnvelopeCacheKeyProvider
import dev.ipf.whitenoise.android.state.MediaQuality
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/**
 * Issue #5965: editor sources are sealed with a software key kept in a wrapped file. If that file is lost, the
 * originals it sealed are gone, but the photos already prepared in the draft must still be sendable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PhotoDraftStagerLostSourceKeyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val fixture = Files.createTempDirectory("editor-source-key-loss").toFile()
    private val wrappedKey = File(fixture, EDITOR_SOURCE_WRAPPED_KEY_FILE)
    private val records = InMemoryEditorStrings()
    private val gateway = InMemoryMessageDraftGateway()
    private val dispatcher = UnconfinedTestDispatcher()
    private val sessions = EditorSessionStore(InMemoryEditorStrings())
    private var nextLease = 0

    /** Starts every test with no registered picker streams. */
    @Before
    fun resetResolver() = ShadowContentResolver.reset()

    /** Removes picker streams and the on-disk store. */
    @After
    fun cleanUp() {
        ShadowContentResolver.reset()
        fixture.deleteRecursively()
    }

    /** After the wrapped key is lost, reopening a draft photo yields its prepared attachment, ready to send. */
    @Test
    fun preparedPhotosStaySendableWhenTheSourceKeyIsLost() =
        runTest {
            val uri = Uri.parse("content://photo-editor/picked")
            shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(pngBytes()) }
            val picked = stager().stage(uri, SLOT, ACCOUNT, GROUP, MediaQuality.Standard)
            assertTrue(picked is PhotoDraftStageResult.Success)
            val prepared =
                gateway.current
                    ?.mediaAttachments
                    .orEmpty()
                    .single()

            assertTrue(wrappedKey.delete())
            val reopened = stager().stage(uri, SLOT, ACCOUNT, GROUP, MediaQuality.Standard)

            val photo = (reopened as PhotoDraftStageResult.PreparedOnly).photo
            assertEquals(prepared.id, photo.attachment.id)
            assertTrue(prepared.plaintext.isNotEmpty())
            assertArrayEquals(prepared.plaintext, photo.pendingAttachment().plaintextBytes)
        }

    /** A stager over a fresh source store on [fixture], as after a process restart. */
    private fun stager(): PhotoDraftStager {
        val kek = SecretKeySpec(ByteArray(32) { 3 }, "AES")
        val envelope = EnvelopeCacheKeyProvider(AtomicFile(wrappedKey), { kek }, {}, { true })
        val legacyKey = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
        val sources =
            EditorSourceStore(
                payloads =
                    envelopeEditorPayloads(
                        editorSourceDir(fixture),
                        legacyEditorSourceDir(fixture),
                        envelope,
                        legacyKey,
                        {},
                        BUDGET,
                        BUDGET,
                    ),
                records = records,
                newId = { "lease-${nextLease++}" },
            )
        return PhotoDraftStager(
            contentResolver = app.contentResolver,
            sources = sources,
            sessions = sessions,
            renderer = PhotoEditorRenderer(renderDispatcher = dispatcher, memoryBudgetBytes = { Long.MAX_VALUE }),
            drafts = MessageDraftRepository(gateway, sessions, dispatcher),
            ioDispatcher = dispatcher,
        )
    }

    /** A small PNG every quality can prepare. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xFF336699.toInt())
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val SLOT = "slot-a"
        const val BUDGET = 64L * 1024L * 1024L
    }
}
