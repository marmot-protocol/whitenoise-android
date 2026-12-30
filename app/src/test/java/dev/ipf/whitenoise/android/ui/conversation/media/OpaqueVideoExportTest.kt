package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.verifiedTestPhoto
import dev.ipf.whitenoise.android.state.verifiedTestText
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.NoDrafts
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.runningLocalAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.ContinuationInterceptor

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

    private val video =
        verifiedTestPhoto().copy(
            kind = AttachmentKindFfi.MP4,
            declaredMediaType = "video/mp4",
            fileName = "clip.mp4",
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

    /** An evicted verdict requires a new verified lease, never a filename pasted on stale playback bytes. */
    @Test
    fun missingVerdictExportsOnlyTheReacquiredBytesAndClosesOffMain() =
        runTest {
            val caller = Thread.currentThread()
            val cached = File.createTempFile("playback", ".mp4", context.cacheDir)
            val fresh = DeleteRecordingFile(File.createTempFile("native", ".lease", context.cacheDir).path)
            try {
                cached.writeBytes(byteArrayOf(1))
                fresh.writeBytes(byteArrayOf(2))
                val exported =
                    cached.withVerifiedVideoExport(
                        lookup = { null },
                        canAcquire = { true },
                        acquire = { AttachmentPlaintext.Lease(DiskByteCacheLease(fresh), video) },
                    ) { export ->
                        assertEquals("clip.mp4", export.fileName)
                        assertEquals("video/mp4", export.mediaType)
                        export.file.readBytes()
                    }
                assertArrayEquals(byteArrayOf(2), exported)
                assertArrayEquals(byteArrayOf(1), cached.readBytes())
                assertFalse(fresh.exists())
                assertNotSame(caller, checkNotNull(fresh.deletedOn))
            } finally {
                cached.delete()
                fresh.delete()
            }
        }

    /** Refusals are final. Only an absent verdict and an affirmative live policy allow a download. */
    @Test
    fun heldOrMismatchedPlaybackNeverFetchesOrExports() =
        runTest {
            val cached = File.createTempFile("playback", ".mp4", context.cacheDir)
            try {
                cached.writeBytes(byteArrayOf(1))
                val mismatch = video.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
                for (metadata in listOf(null, mismatch)) {
                    val failure =
                        runCatching {
                            cached.withVerifiedVideoExport<Unit>(
                                lookup = { metadata },
                                canAcquire = { metadata != null },
                                acquire = { error("must not download") },
                            ) { error("must not export") }
                        }.exceptionOrNull()
                    assertTrue(failure is IOException)
                }
            } finally {
                cached.delete()
            }
        }

    /** A cold export must release refused and cancelled native leases, with no UI-thread delete. */
    @Test
    fun coldExportRejectsUnverifiedLeaseAndPropagatesCancellation() =
        runTest {
            val caller = Thread.currentThread()
            for (metadata in listOf(null, video)) {
                val file = DeleteRecordingFile(File.createTempFile("native", ".lease", context.cacheDir).path)
                val failure =
                    runCatching {
                        null.withVerifiedVideoExport<Unit>(
                            lookup = { error("no playback file") },
                            canAcquire = { true },
                            acquire = { AttachmentPlaintext.Lease(DiskByteCacheLease(file), metadata) },
                        ) { throw CancellationException("owner changed") }
                    }.exceptionOrNull()
                if (metadata == null) {
                    assertTrue(failure is IOException)
                } else {
                    assertTrue(failure is CancellationException)
                }
                assertFalse(file.exists())
                assertNotSame(caller, checkNotNull(file.deletedOn))
            }
        }

    /** A sniffed video with a conflicting declaration cannot be published as a public gallery item. */
    @Test
    fun mismatchedVideoIsRejectedBeforeMediaStoreInsert() {
        val file = File.createTempFile("native", ".lease", context.cacheDir)
        val provider = RecordingMediaProvider(file, context.contentResolver)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        try {
            val mismatch = video.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
            AttachmentPlaintext.Lease(DiskByteCacheLease(file), mismatch).use { source ->
                val failure =
                    runCatching {
                        saveAttachmentToMediaStore(context, source, "sender.pdf", "application/pdf") {}
                    }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertNull(provider.insertedCollection)
            }
        } finally {
            ShadowContentResolver.reset()
            file.delete()
        }
    }

    /** A cold-process local video upload cached only on encrypted disk still exports after hydrating L2. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun coldDiskCachedLocalUploadExportsAfterHydration() =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            val cacheDir = Files.createTempDirectory("cold-local-video-export").toFile()
            val keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }
            val accountRef = "local-video-account"
            val accountId = "01" + "00".repeat(31)
            val groupId = "04" + "00".repeat(31)
            val messageId = "12" + "00".repeat(31)
            val payload = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)
            val cacheKey = mediaCacheKey(accountRef, groupId, messageId, 0)
            DiskByteCache(cacheDir, maxBytes = 4096, keyProvider = keyProvider).put(cacheKey, payload)
            val coldCache = DiskByteCache(cacheDir, maxBytes = 4096, keyProvider = keyProvider)
            val appState = coldLocalVideoAppState(accountRef, accountId, coldCache)
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = msgMediaGroup(groupId, "Local Video", listOf(accountId)),
                )
            val videoRef = attachmentReference("clip.mp4", "video/mp4", "a".repeat(64), "b".repeat(64), "c".repeat(24))
            try {
                assertFalse(controller.hasCachedAttachment(messageId, 0))
                val exported =
                    withMaterializedVideoFile(context, controller, messageId, 0, videoRef, mine = true) { export ->
                        assertEquals("clip.mp4", export.fileName)
                        assertEquals("video/mp4", export.mediaType)
                        export.file.readBytes()
                    }
                assertArrayEquals(payload, exported)
                val videoDir = File(context.cacheDir, dev.ipf.whitenoise.android.media.MediaCacheDirs.VIDEO)
                assertTrue(
                    "export-only local upload materialization must not leave plaintext behind",
                    videoDir.listFiles().orEmpty().isEmpty(),
                )
            } finally {
                finishMediaFixture(controller, appState)
                Dispatchers.resetMain()
                cacheDir.deleteRecursively()
            }
        }

    private fun coldLocalVideoAppState(
        accountRef: String,
        accountId: String,
        coldCache: DiskByteCache,
    ): WhiteNoiseAppState {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name) {
                    "retainedAttachmentAsset" -> null
                    "toString" -> "ColdLocalUploadMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoDrafts),
            accountIdHexResolver = { accountId },
            accounts = listOf(runningLocalAccount(accountRef, accountId)),
            activeAccountRef = accountRef,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("diskMediaCache")
                .apply { isAccessible = true }
                .set(state, coldCache)
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }
    }

    /** Record lease deletion without depending on the name of the IO dispatcher thread. */
    private class DeleteRecordingFile(
        path: String,
    ) : File(path) {
        @Volatile var deletedOn: Thread? = null

        override fun delete(): Boolean {
            deletedOn = Thread.currentThread()
            return super.delete()
        }
    }
}
