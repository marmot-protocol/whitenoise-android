package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.media.AttachmentHandoffProvider
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.state.AttachmentHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentHandoffGateway
import dev.ipf.whitenoise.android.state.AttachmentHandoffRuntime
import dev.ipf.whitenoise.android.state.DeviceEraseResult
import dev.ipf.whitenoise.android.state.HandoffTransferControl
import dev.ipf.whitenoise.android.state.MessageHandoffRequest
import dev.ipf.whitenoise.android.state.NativeAttachmentTarget
import dev.ipf.whitenoise.android.state.clearAndroidAppData
import dev.ipf.whitenoise.android.ui.common.useTestWorkManager
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentHandoffFlowsTest {
    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var accountsRoot: File
    private lateinit var coordinatorScope: CoroutineScope

    /** Initializes a clean shared registry and accounts root before each test. */
    @Before
    fun setUp() {
        AttachmentHandoffRegistry.shared.clearForTesting()
        accountsRoot = attachmentHandoffAccountsRoot(app).apply { mkdirs() }
        coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        File(app.cacheDir, MediaCacheDirs.SHARED).listFiles()?.forEach(File::delete)
    }

    /** Detaches test runtime hooks and cleans up temporary accounts files. */
    @After
    fun tearDown() {
        AttachmentHandoffRuntime.detachForTesting()
        coordinatorScope.cancel()
        AttachmentHandoffRegistry.shared.clearForTesting()
        accountsRoot.deleteRecursively()
    }

    /** Verifies external open uses opaque handoff URIs and retains dispatched leases without shared_media copies. */
    @Test
    fun externalOpenUsesOpaqueHandoffProviderUriAndRetainsDispatchedLeaseWithoutCopyingToSharedMedia() =
        runBlocking {
            val released = CopyOnWriteArrayList<String>()
            val file = createHandoffFile("acct1", LEASE_1, "manual.pdf", "%PDF-1.7".encodeToByteArray())
            val coordinator = newCoordinator(mapOf(0 to (LEASE_1 to (file to pdfVerification("manual.pdf")))), released)

            val handoff = coordinator.acquireMessageHandoff(messageRequest(index = 0))!!
            val handoffFile = AttachmentHandoffFile(handoff)
            val result =
                openAttachmentExternally(
                    context = app,
                    source = handoffFile,
                    mediaType = "application/pdf",
                    fileName = "manual.pdf",
                )
            handoffFile.releaseHandoffIfUndispatched()

            assertEquals(OpenAttachmentResult.Opened, result)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, launched.action)
            assertEquals(attachmentHandoffAuthority(app), launched.data?.authority)
            assertEquals("application/pdf", launched.type)
            assertTrue((launched.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertEquals(launched.data, launched.clipData?.getItemAt(0)?.uri)
            assertTrue("dispatched lease must remain active after launch returns", handoff.isActive())
            assertTrue(released.isEmpty())
            assertTrue("shared_media must remain empty for MDK handoff open", sharedFiles().isEmpty())
        }

    /** Verifies verified APK install uses handoff URIs while spoofed/refused APKs release undispatched leases. */
    @Test
    fun verifiedApkInstallerOpenUsesHandoffUriAndRefusedApkReleasesUndispatchedLease() =
        runBlocking {
            val released = CopyOnWriteArrayList<String>()
            val releaseLatch = CountDownLatch(1)
            val validApk = createHandoffFile("acct1", LEASE_1, "app.apk", minimalValidApkBytes())
            val spoofedJpgAsApk = createHandoffFile("acct1", LEASE_2, "photo.jpg", "not-an-apk".encodeToByteArray())
            val coordinator =
                newCoordinator(
                    records =
                        mapOf(
                            0 to (LEASE_1 to (validApk to apkVerification("app.apk"))),
                            1 to (LEASE_2 to (spoofedJpgAsApk to jpegVerification("photo.jpg"))),
                        ),
                    released = released,
                    onReleased = { if (it == LEASE_2) releaseLatch.countDown() },
                )

            val apkHandoff = coordinator.acquireMessageHandoff(messageRequest(index = 0))!!
            val apkResult =
                openAttachmentExternally(
                    context = app,
                    source = AttachmentHandoffFile(apkHandoff),
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "app.apk",
                    selfUpdateEnabled = true,
                    sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                    canRequestPackageInstalls = { true },
                )
            assertEquals(OpenAttachmentResult.Opened, apkResult)
            val installIntent = shadowOf(app).nextStartedActivity
            assertEquals(Intent.ACTION_INSTALL_PACKAGE, installIntent.action)
            assertEquals(attachmentHandoffAuthority(app), installIntent.data?.authority)
            assertEquals(ANDROID_PACKAGE_MIME, installIntent.type)
            assertTrue(apkHandoff.isActive())

            // A JPEG named `.apk` must not open as an installer and its undispatched lease must release.
            val spoofedHandoff = coordinator.acquireMessageHandoff(messageRequest(index = 1))!!
            val spoofedFile = AttachmentHandoffFile(spoofedHandoff)
            val spoofedResult =
                openAttachmentExternally(
                    context = app,
                    source = spoofedFile,
                    mediaType = ANDROID_PACKAGE_MIME,
                    fileName = "photo.apk",
                    selfUpdateEnabled = true,
                )
            spoofedFile.releaseHandoffIfUndispatched()

            assertEquals(OpenAttachmentResult.SaveOnly, spoofedResult)
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS))
            assertFalse(spoofedHandoff.isActive())
            assertTrue(LEASE_2 in released)
        }

    /** Verifies outbound share uses handoff URIs, retains on launch, and rolls back all leases on partial failure. */
    @Test
    fun outboundShareUsesHandoffUrisRetainsOnLaunchAndRollsBackAllLeasesOnFailure() =
        runBlocking {
            registerShareTarget("application/pdf")
            val released = CopyOnWriteArrayList<String>()
            val rollbackLatch = CountDownLatch(1)
            val f1 = createHandoffFile("acct1", LEASE_1, "one.pdf", "one".encodeToByteArray())
            val f2 = createHandoffFile("acct1", LEASE_2, "two.pdf", "two".encodeToByteArray())
            val coordinator =
                newCoordinator(
                    records =
                        mapOf(
                            0 to (LEASE_1 to (f1 to pdfVerification("one.pdf"))),
                            1 to (LEASE_2 to (f2 to pdfVerification("two.pdf"))),
                        ),
                    released = released,
                    onReleased = { if (it == LEASE_1) rollbackLatch.countDown() },
                )

            val sources =
                listOf(
                    MessageShareAttachmentSource.Confirmed(0, pdfRef("one.pdf"), MSG_A),
                    MessageShareAttachmentSource.Confirmed(1, pdfRef("two.pdf"), MSG_A),
                )

            // Partial failure on item 2 must roll back item 1's undispatched lease.
            val partialFailure =
                runCatching {
                    stageMessageShareStreams(
                        context = app,
                        accountRef = "alice",
                        sources = sources,
                        acquireHandoff = { source ->
                            if (source.attachmentIndex == 0) {
                                coordinator.acquireMessageHandoff(messageRequest(index = 0))
                            } else {
                                throw IOException("second lease failed")
                            }
                        },
                    ) { error("legacy fallback must not run when handoff fails") }
                }.exceptionOrNull()
            assertTrue(partialFailure is IOException)
            assertTrue(rollbackLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(LEASE_1), released)

            // Successful multi-file share marks both leases dispatched and leaves shared_media untouched.
            released.clear()
            val staged =
                stageMessageShareStreams(
                    context = app,
                    accountRef = "alice",
                    sources = sources,
                    acquireHandoff = { source ->
                        coordinator.acquireMessageHandoff(messageRequest(index = source.attachmentIndex))
                    },
                ) { error("legacy fallback must not run when MDK handoff succeeds") }
            assertEquals(2, staged.streams.size)
            assertTrue(staged.streams.all { it.uri.authority == attachmentHandoffAuthority(app) })
            assertTrue(sharedFiles().isEmpty())

            launchStagedMessageShare(staged, app) { Result.success(Unit) }
            assertEquals(2, coordinator.activeLeaseCount())
            assertEquals(6L, coordinator.dispatchedByteCount())
            assertTrue(released.isEmpty())
        }

    /** Verifies Erase All App Data revokes and releases every active handoff before clearing storage. */
    @Test
    fun eraseAllAppDataRetiresAllActiveHandoffsBeforeStorageClear() =
        runBlocking {
            useTestWorkManager(app)
            val released = CopyOnWriteArrayList<String>()
            val file = createHandoffFile("acct1", LEASE_1, "secret.pdf", "secret".encodeToByteArray())
            val coordinator = newCoordinator(mapOf(0 to (LEASE_1 to (file to pdfVerification("secret.pdf")))), released)
            AttachmentHandoffRuntime.attach(coordinator)

            val handoff = coordinator.acquireMessageHandoff(messageRequest(index = 0))!!
            handoff.markDispatched()
            assertTrue(handoff.isActive())

            var activeDuringStorageClear = true
            val eraseResult =
                clearAndroidAppData(app, hasWindowFocus = { true }) {
                    activeDuringStorageClear = handoff.isActive()
                    true
                }

            assertEquals(DeviceEraseResult.Requested, eraseResult)
            assertFalse("handoff must be revoked/released before storage clear", activeDuringStorageClear)
            assertEquals(listOf(LEASE_1), released)
            assertTrue(AttachmentHandoffRegistry.shared.snapshot().isEmpty())
        }

    /** Verifies cancelling stageMessageShareStreams before return still releases acquired handoffs in finally. */
    @Test
    fun stageMessageShareStreamsCancellationStillReleasesAcquiredHandoffs() =
        runBlocking {
            val released = CopyOnWriteArrayList<String>()
            val releaseLatch = CountDownLatch(1)
            val acquired = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            val f1 = createHandoffFile("acct1", LEASE_1, "one.pdf", "one".encodeToByteArray())
            val coordinator =
                newCoordinator(
                    records = mapOf(0 to (LEASE_1 to (f1 to pdfVerification("one.pdf")))),
                    released = released,
                    onReleased = { if (it == LEASE_1) releaseLatch.countDown() },
                )
            val sources =
                listOf(
                    MessageShareAttachmentSource.Confirmed(0, pdfRef("one.pdf"), MSG_A),
                    MessageShareAttachmentSource.Confirmed(1, pdfRef("two.pdf"), MSG_A),
                )

            val job =
                async(Dispatchers.Default) {
                    stageMessageShareStreams(
                        context = app,
                        accountRef = "alice",
                        sources = sources,
                        acquireHandoff = { source ->
                            if (source.attachmentIndex == 0) {
                                coordinator.acquireMessageHandoff(messageRequest(index = 0)).also {
                                    acquired.complete(Unit)
                                }
                            } else {
                                proceed.await()
                                null
                            }
                        },
                    ) { error("must not fall back after cancellation") }
                }
            acquired.await()
            job.cancel()
            assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
            assertTrue("cancelled share must release acquired lease", releaseLatch.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(LEASE_1), released)
        }

    /** Verifies confirmed vCard handoffs serve text/vcard while non-text kinds ignore a vCard override. */
    @Test
    fun confirmedVcardHandoffServesTextVcardWhileNonTextIgnoresOverride() =
        runBlocking {
            val vcardBytes = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Alice\r\nEND:VCARD\r\n".encodeToByteArray()
            val vcfFile = createHandoffFile("acct1", LEASE_1, "alice.vcf", vcardBytes)
            val jpgFile = createHandoffFile("acct1", LEASE_2, "photo.jpg", "jpg".encodeToByteArray())
            val coordinator =
                newCoordinator(
                    records =
                        mapOf(
                            0 to (LEASE_1 to (vcfFile to textVerification("alice.vcf"))),
                            1 to (LEASE_2 to (jpgFile to jpegVerification("photo.jpg"))),
                        ),
                    released = CopyOnWriteArrayList(),
                )
            val authority = attachmentHandoffAuthority(app)
            val info = app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
            val provider = Robolectric.buildContentProvider(AttachmentHandoffProvider::class.java).create(info).get()

            val vcardHandoff =
                coordinator.acquireMessageHandoff(messageRequest(index = 0).copy(mimeTypeOverride = "text/vcard"))!!
            assertEquals("text/vcard", vcardHandoff.verifiedMime)
            assertEquals("text/vcard", provider.getType(vcardHandoff.uri))
            assertArrayEquals(arrayOf("text/vcard"), provider.getStreamTypes(vcardHandoff.uri, "text/vcard"))
            provider.openTypedAssetFile(vcardHandoff.uri, "text/vcard", null).use { afd ->
                assertArrayEquals(vcardBytes, afd.createInputStream().use { it.readBytes() })
            }

            val jpgHandoff =
                coordinator.acquireMessageHandoff(messageRequest(index = 1).copy(mimeTypeOverride = "text/vcard"))!!
            assertEquals("image/jpeg", jpgHandoff.verifiedMime)
            assertEquals("image/jpeg", provider.getType(jpgHandoff.uri))
        }

    /** Verifies audio-only MP4 uses audio/mp4 and .m4a consistently across provider, confirmation, and open intent. */
    @Test
    fun audioOnlyMp4ExternalOpenAndConfirmationMatchProviderAudioMime() =
        runBlocking {
            val file = createHandoffFile("acct1", LEASE_1, "voice.mp4", "ftyp".encodeToByteArray())
            val coordinator =
                newCoordinator(
                    records = mapOf(0 to (LEASE_1 to (file to audioOnlyMp4Verification("voice.mp4")))),
                    released = CopyOnWriteArrayList(),
                )
            val authority = attachmentHandoffAuthority(app)
            val info = app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)!!
            val provider = Robolectric.buildContentProvider(AttachmentHandoffProvider::class.java).create(info).get()

            val handoff = coordinator.acquireMessageHandoff(messageRequest(index = 0))!!
            val handoffFile = AttachmentHandoffFile(handoff)
            assertEquals("audio/mp4", provider.getType(handoff.uri))
            assertEquals("voice.m4a", handoff.displayName)

            val prompt = resolveExternalOpenConfirmationPrompt(handoffFile, "audio/mp4", "voice.m4a")
            assertNotNull(prompt)
            assertEquals("audio/mp4", prompt!!.verifiedMime)
            assertEquals("voice.m4a", prompt.fileName)

            val result = openAttachmentExternally(app, handoffFile, "audio/mp4", "voice.m4a")
            assertEquals(OpenAttachmentResult.Opened, result)
            val launched = shadowOf(app).nextStartedActivity
            assertEquals("audio/mp4", launched.type)
            assertEquals(handoff.uri, launched.data)
        }

    /** Builds a coordinator backed by [records] for flow tests. */
    private fun newCoordinator(
        records: Map<Int, Pair<String, Pair<File, AttachmentVerificationFfi>>>,
        released: CopyOnWriteArrayList<String>,
        onReleased: (String) -> Unit = {},
    ): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = attachmentHandoffAuthority(app),
            gateway =
                object : AttachmentHandoffGateway {
                    /** Returns the fixture handoff record for [target]. */
                    override suspend fun openMessageHandoff(
                        accountRef: String,
                        groupIdHex: String,
                        target: AttachmentLocalTargetFfi,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi? {
                        val (lease, fileAndVerification) = records[target.attachmentIndex.toInt()] ?: return null
                        val (file, verification) = fileAndVerification
                        return AttachmentHandoffFfi(
                            lease = lease,
                            path = file.absolutePath,
                            byteCount = file.length().toULong(),
                            mediaType = verification.declaredMediaType,
                            fileName = verification.fileName,
                            verification = verification,
                        )
                    }

                    /** Returns null for unused draft handoffs in message-flow tests. */
                    override suspend fun openDraftHandoff(
                        accountRef: String,
                        revision: MessageDraftRevisionFfi,
                        attachmentId: String,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi? = null

                    /** Records [lease] release and notifies [onReleased]. */
                    override suspend fun releaseHandoff(lease: String) {
                        released += lease
                        onReleased(lease)
                    }
                },
            revokeGrant = { uri -> app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) },
            allowedRoot = { accountsRoot },
            registry = AttachmentHandoffRegistry.shared,
            newControl = {
                object : HandoffTransferControl {
                    private val cancelled = AtomicBoolean(false)

                    /** Records transfer cancellation. */
                    override fun cancel() = cancelled.set(true)

                    /** Reports whether cancellation was requested. */
                    override fun isCancelled(): Boolean = cancelled.get()

                    /** Returns zero synthetic progress bytes. */
                    override fun processedBytes(): ULong = 0uL

                    /** No-op close for fake control. */
                    override fun close() = Unit
                }
            },
            releaseRetryDelaysMs = listOf(1L),
            ioDispatcher = Dispatchers.IO,
            coordinatorScope = coordinatorScope,
        )

    /** Creates a confined handoff file under [accountsRoot]. */
    private fun createHandoffFile(
        accountDir: String,
        lease: String,
        fileName: String,
        bytes: ByteArray,
    ): File =
        File(accountsRoot, "$accountDir/handoff/$lease/$fileName").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

    /** Builds a [MessageHandoffRequest] for [index]. */
    private fun messageRequest(index: Int) =
        MessageHandoffRequest(
            accountRef = "alice",
            groupIdHex = GROUP_HEX,
            target = NativeAttachmentTarget(MSG_A, MSG_A, index),
            ciphertextSha256 = HASH_A,
        )

    /** Builds a PDF [MediaAttachmentReferenceFfi] for [fileName]. */
    private fun pdfRef(fileName: String) =
        attachmentReference(
            locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://cdn.example.test/blob")),
            ciphertextSha256 = HASH_A,
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(48),
            fileName = fileName,
            mediaType = "application/pdf",
        )

    /** Registers a synthetic external share receiver for [mediaType]. */
    private fun registerShareTarget(mediaType: String) {
        val application = ApplicationInfo().apply { packageName = "com.example.receiver" }
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND_MULTIPLE).setType(mediaType),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        packageName = "com.example.receiver"
                        name = "com.example.receiver.ShareActivity"
                        exported = true
                        applicationInfo = application
                    }
            },
        )
    }

    /** Lists any files written to legacy `shared_media/`. */
    private fun sharedFiles(): List<File> =
        File(app.cacheDir, MediaCacheDirs.SHARED)
            .listFiles()
            ?.filter(File::isFile)
            .orEmpty()

    private companion object {
        const val GROUP_HEX = "ab12cd34ab12cd34ab12cd34ab12cd34"
        const val MSG_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val HASH_A = "1111111111111111111111111111111111111111111111111111111111111111"
        const val LEASE_1 = "0123456789abcdef0123456789abcdef"
        const val LEASE_2 = "1123456789abcdef0123456789abcdef"

        /** Builds a verified PDF verdict. */
        fun pdfVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.PDF,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "application/pdf",
                openClass = AttachmentOpenClassFfi.DOCUMENT,
                fileName = fileName,
            )

        /** Builds a verified APK verdict. */
        fun apkVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.APK,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = ANDROID_PACKAGE_MIME,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                fileName = fileName,
            )

        /** Builds a verified JPEG verdict. */
        fun jpegVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.JPEG,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "image/jpeg",
                openClass = AttachmentOpenClassFfi.MEDIA,
                fileName = fileName,
            )

        /** Builds a verified plain-text verdict (used by confirmed `.vcf` cards). */
        fun textVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.PLAIN_TEXT,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "text/vcard",
                openClass = AttachmentOpenClassFfi.DOCUMENT,
                fileName = fileName,
            )

        /** Builds a verified audio-only MP4 voice-note verdict. */
        fun audioOnlyMp4Verification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.MP4,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "audio/mp4",
                openClass = AttachmentOpenClassFfi.MEDIA,
                fileName = fileName,
            )

        /** Builds a minimal valid APK ZIP archive with binary AndroidManifest.xml header. */
        fun minimalValidApkBytes(): ByteArray {
            val manifest = byteArrayOf(0x03, 0x00, 0x08, 0x00, 0x08, 0x00, 0x00, 0x00)
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(manifest)
                zip.closeEntry()
            }
            return output.toByteArray()
        }
    }
}
