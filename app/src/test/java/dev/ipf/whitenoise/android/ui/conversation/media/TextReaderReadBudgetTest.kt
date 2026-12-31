package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.LOCAL_UPLOAD_CACHE_NAMESPACE
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.attachmentDownloadWorkName
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.runMainLooperTest
import dev.ipf.whitenoise.android.ui.common.useTestWorkManager
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The readers read a downloaded file through the production path, which may copy it to disk first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TextReaderReadBudgetTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val fixture =
        MediaDownloadIntegrationFixture(diskNamespace = LOCAL_UPLOAD_CACHE_NAMESPACE).apply { verifyHtml() }

    /** Records background downloads without running them. */
    @Before
    fun setUp() = useTestWorkManager(context)

    /** Releases only this test's files. */
    @After
    fun tearDown() = fixture.close()

    /** A downloaded file one byte over the limit is refused from its size, so a full disk cannot fail it first. */
    @Test
    fun oversizedFileIsRefusedBeforeItsBodyIsRead() {
        fixture.retainNatively(0, ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1))

        val failure = runCatching { load() }.exceptionOrNull()

        assertTrue("expected a too-large refusal, got $failure", failure is AttachmentTooLargeToPresentException)
        assertEquals("the body was copied before it was refused", 0, fixture.nativeAssetReads.get())
        assertEquals("too large offers no Retry", HtmlReaderError.Unavailable, htmlReaderError(failure))
        assertEquals("a background job would copy the whole file", 0, queuedDownloads())
    }

    /** Storage too full for even the copy's directory still shows a too-large file as too large, without Retry. */
    @Test
    fun oversizedFileIsRefusedWhenTheCopyDirectoryCannotBeCreated() {
        fixture.retainNatively(0, ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1))
        val root = fixture.disk.siblingCacheRoot()
        assertTrue(root.setWritable(false))
        try {
            assertFalse("the directory must be impossible to create", File(root, "probe").mkdir())

            val failure = runCatching { load() }.exceptionOrNull()

            assertTrue("expected a too-large refusal, got $failure", failure is AttachmentTooLargeToPresentException)
            assertEquals("too large offers no Retry", HtmlReaderError.Unavailable, htmlReaderError(failure))
        } finally {
            root.setWritable(true)
        }
    }

    /** The user's own upload is held in the host cache; a full disk cannot turn a large one into a new download. */
    @Test
    fun oversizedOwnUploadIsRefusedWhenItCannotBeCopied() {
        fixture.disk.put(request(0).cacheKey(), ByteArray(2 * 1024 * 1024))
        val directory = File(fixture.disk.siblingCacheRoot(), "encrypted")
        assertTrue(directory.setWritable(false))
        try {
            assertFalse("a copy must be impossible to create", File(directory, "probe").mkdir())

            val load = runCatching { runBlocking { withTimeout(LOAD_TIMEOUT_MS) { loadFirst(mine = true) } } }
            val failure = load.exceptionOrNull()

            assertTrue("expected a too-large refusal, got $failure", failure is AttachmentTooLargeToPresentException)
            assertEquals("a background job would download it again", 0, queuedDownloads())
        } finally {
            directory.setWritable(true)
        }
    }

    /** Android can delete a cached upload behind the index; it is then missing and downloaded, not too large. */
    @Test
    fun evictedOwnUploadIsDownloadedAgain() =
        runMainLooperTest {
            fixture.disk.put(request(0).cacheKey(), ByteArray(2 * 1024 * 1024))
            val encrypted = File(fixture.disk.siblingCacheRoot(), "encrypted")
            assertTrue(checkNotNull(encrypted.listFiles()).single { it.extension == "enc" }.delete())
            val body = "<h1>Day overview</h1>".toByteArray()

            val loaded = async { loadFirst(mine = true) }
            val download = withTimeout(LOAD_TIMEOUT_MS) { fixture.entered.receive() }
            assertEquals(1, queuedDownloads())
            download.succeed(body)

            assertArrayEquals(body, loaded.await())
        }

    /** A file this device does not hold yet still gets a background download that outlives the reader. */
    @Test
    fun missingFileQueuesABackgroundDownload() =
        runMainLooperTest {
            val body = "<h1>Day overview</h1>".toByteArray()
            val leases = File(fixture.disk.siblingCacheRoot(), "native_attachment_leases").apply { mkdirs() }
            val orphan = File(leases, "lease-orphan.tmp").apply { writeText("left by a crashed copy") }
            val loaded = async { loadFirst() }
            val download = fixture.entered.receive()
            assertFalse("the download may need the space a crashed copy still uses", orphan.exists())
            assertEquals(1, queuedDownloads())
            download.succeed(body)

            assertArrayEquals(body, loaded.await())
        }

    /** The limit does not refuse a file that fits. */
    @Test
    fun fileAtTheLimitIsRead() {
        val body = ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES) { 'a'.code.toByte() }
        fixture.retainNatively(0, body)

        assertArrayEquals(body, load())
    }

    /** Loads the first attachment the way a received file's reader does. */
    private fun load(): ByteArray = runBlocking { loadFirst() }

    /** The production load of the first attachment. */
    private suspend fun loadFirst(mine: Boolean = false): ByteArray {
        val controller = fixture.groupController()
        return loadTextReaderBytes(controller, request(0).messageIdHex, 0, reference(0), mine)
    }

    /** Background downloads of the first attachment that were ever queued. */
    private fun queuedDownloads(): Int {
        val name = attachmentDownloadWorkName(request(0))
        return WorkManager
            .getInstance(context)
            .getWorkInfosForUniqueWork(name)
            .get()
            .size
    }

    private companion object {
        const val LOAD_TIMEOUT_MS = 10_000L
    }
}
