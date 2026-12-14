package dev.ipf.whitenoise.android.media

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.conversation.messages.publicJpegPreviewOwnerCurrent
import dev.ipf.whitenoise.android.ui.conversation.messages.publicJpegPreviewUrls
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PublicJpegPreviewsTest {
    private val digest = "ab".repeat(32)

    /** Direct JPEG previews require both validation and unmetered Wi-Fi. */
    @Test
    fun wifiRequiresValidatedInternetAndRejectsMeteredNetworks() {
        val account = testAccount("alice", "aa".repeat(32))
        val state = emptyAppState(accounts = listOf(account), activeAccountRef = "alice")

        state.network.hasActiveNetworkSnapshot = true
        state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        val tracker = state.network.validatedInternetNetworks
        assertFalse(state.publicJpegPreviewNetworkAllowed())
        tracker.update(1L, available = true)
        assertTrue(state.publicJpegPreviewNetworkAllowed())
        state.network.activeNetworkTypesSnapshot =
            setOf(MediaAutoDownloadNetwork.WiFi, MediaAutoDownloadNetwork.Metered)
        assertFalse(state.publicJpegPreviewNetworkAllowed())
        tracker.update(1L, available = false)
        assertFalse(state.publicJpegPreviewNetworkAllowed())
    }

    @Test
    fun onlyDirectHttpsContentAddressedJpegLocatorsAreEligible() {
        listOf("", ".jpg", ".jpeg").forEach { suffix ->
            assertEquals(digest, publicJpegDigest("https://images.example/$digest$suffix"))
        }
        listOf(
            "http://images.example/$digest.jpg",
            "https://reader:secret@images.example/$digest.jpg",
            "https://images.example:8080/$digest.jpg",
            "https://images.example/$digest.png",
            "https://images.example/image.jpg",
            "https://images.example/nested/$digest.jpg",
            "https://images.example/$digest.jpg?track=reader",
            "https://images.example/$digest.jpg#fragment",
            "data:image/jpeg;base64,test",
        ).forEach { assertNull(it, publicJpegDigest(it)) }
    }

    @Test
    fun htmlSvgTruncatedWrongHashAndOversizedBytesNeverReachDecoder() {
        listOf(
            "<html>image</html>".toByteArray(),
            "<svg/>".toByteArray(),
            byteArrayOf(-1, -40, -1),
            ByteArray(PUBLIC_JPEG_MAX_BYTES.toInt() + 1),
        ).forEach { assertFalse(publicJpegPayloadMatches(it, digest)) }
        val multiPicture = byteArrayOf(-1, -40, -1, -30, 0, 6, 77, 80, 70, 0, -1, -38, 0, 2, -1, -39)
        val hash = MessageDigest.getInstance("SHA-256").digest(multiPicture).joinToString("") { "%02x".format(it) }
        assertFalse(publicJpegPayloadMatches(multiPicture, hash))
    }

    @Test
    fun realStaticJpegIsAcceptedButConcatenatedImagesAndTrailingDataAreRejected() {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 80, output))
        val bytes = output.toByteArray()

        fun hash(value: ByteArray) =
            MessageDigest
                .getInstance("SHA-256")
                .digest(value)
                .joinToString("") { "%02x".format(it) }
        assertTrue(publicJpegPayloadMatches(bytes, hash(bytes)))
        val concatenated = bytes + bytes
        assertFalse(publicJpegPayloadMatches(concatenated, hash(concatenated)))
        val trailing = bytes + byteArrayOf(1, 2, 3)
        assertFalse(publicJpegPayloadMatches(trailing, hash(trailing)))
        assertFalse(publicJpegPayloadMatches(bytes, digest))
    }

    @Test
    fun staticJpegAboveOneMebibyteIsAdmittedButFourMebibyteCeilingRemainsBounded() {
        val accepted = jpegWithComments(18)
        val rejected = jpegWithComments(65)

        fun hash(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
        assertTrue(accepted.size > 1_048_576)
        assertTrue(accepted.size <= PUBLIC_JPEG_MAX_BYTES)
        assertTrue(publicJpegPayloadMatches(accepted, hash(accepted)))
        assertTrue(rejected.size > PUBLIC_JPEG_MAX_BYTES)
        assertFalse(publicJpegPayloadMatches(rejected, hash(rejected)))
    }

    @Test
    fun hashtagParagraphAndBlankLineDoNotHideTheFollowingImageLink() {
        val url = "https://images.example/$digest.jpg"
        val link = autolinkFixture(url, MarkdownAutolinkKindFfi.URI, MarkdownLinkDestinationKindFfi.WEB)
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("#dogstr"))),
                    MarkdownBlockFfi.Paragraph(listOf(link)),
                ),
                false,
                byteArrayOf(0, 1),
            )
        assertEquals(listOf(url), publicJpegPreviewUrls(document))
    }

    /** Valid JPEG comment segments increase encoded size without increasing decoded pixels. */
    private fun jpegWithComments(count: Int): ByteArray {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 80, encoded))
        image.recycle()
        val bytes = encoded.toByteArray()
        val output = ByteArrayOutputStream()
        output.write(bytes, 0, 2)
        repeat(count) {
            output.write(byteArrayOf(-1, -2, -1, -3))
            output.write(ByteArray(65_531))
        }
        output.write(bytes, 2, bytes.size - 2)
        return output.toByteArray()
    }

    @Test
    fun reusedAccountLabelCannotAdmitThePreviousSigningIdentityOrRuntime() {
        val original = testAccount("same-label", "aa".repeat(32))
        val replacement = testAccount("same-label", "bb".repeat(32))
        val originalState = emptyAppState(accounts = listOf(original), activeAccountRef = "same-label")
        val replacedState = emptyAppState(accounts = listOf(replacement), activeAccountRef = "same-label")
        val generation = originalState.runtimeGeneration
        assertTrue(publicJpegPreviewOwnerCurrent(originalState, "same-label", original.accountIdHex, generation))
        val replacementGeneration = replacedState.runtimeGeneration
        assertFalse(
            publicJpegPreviewOwnerCurrent(replacedState, "same-label", original.accountIdHex, replacementGeneration),
        )
        assertFalse(publicJpegPreviewOwnerCurrent(originalState, "same-label", original.accountIdHex, generation + 1))
        val signedOut =
            emptyAppState(accounts = listOf(original.copy(signedOut = true)), activeAccountRef = "same-label")
        assertFalse(
            publicJpegPreviewOwnerCurrent(signedOut, "same-label", original.accountIdHex, signedOut.runtimeGeneration),
        )
    }

    /** A cache-only trim leaves drawn pixels valid and subsequent access still respects consent. */
    @Test
    fun trimmedPreviewKeepsDisplayedPixelsAndReacquiresThroughExistingPolicy() =
        runBlocking {
            val output = ByteArrayOutputStream()
            val seed = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            assertTrue(seed.compress(Bitmap.CompressFormat.JPEG, 80, output))
            val bytes = output.toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val url = "https://images.example/$hash.jpg"
            val loader = PublicJpegPreviewLoader()
            var calls = 0
            val fetch: suspend (String, ULong) -> ByteArray = { _, _ ->
                calls++
                bytes
            }
            val displayed = requireNotNull(loader.load("alice", url, { true }, fetch = fetch))
            loader.trimMemory(PresentationMemoryTrim.EMPTY)
            assertFalse(displayed.isRecycled)
            assertNull(loader.load("alice", url, { false }, fetch = fetch))
            assertEquals(1, calls)
            val restored = requireNotNull(loader.load("alice", url, { true }, fetch = fetch))
            org.junit.Assert.assertSame(restored, loader.load("alice", url, { true }, fetch = fetch))
            assertEquals(2, calls)
        }

    /** A memory hit never queues behind another preview's download, and keeps the owner key and consent gate. */
    @Test
    fun cachedPreviewReturnsWhileAnotherDownloadHoldsTheWorker() =
        runBlocking {
            val output = ByteArrayOutputStream()
            val seed = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            assertTrue(seed.compress(Bitmap.CompressFormat.JPEG, 80, output))
            val bytes = output.toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val url = "https://images.example/$hash.jpg"
            val loader = PublicJpegPreviewLoader()
            val cached = requireNotNull(loader.load("alice", url, { true }) { _, _ -> bytes })
            val started = CompletableDeferred<Unit>()
            val download =
                async {
                    loader.load("alice", "https://images.example/$digest.jpg", { true }) { _, _ ->
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            val hit =
                withTimeout(1_000) {
                    loader.load("alice", url, { true }) { _, _ -> error("a cached preview is not fetched again") }
                }
            org.junit.Assert.assertSame(cached, hit)
            org.junit.Assert.assertSame(cached, loader.cached("alice", url) { true })
            assertNull("consent still gates a memory hit", loader.cached("alice", url) { false })
            assertNull("pixels stay scoped to their owner", loader.cached("bob", url) { true })
            download.cancelAndJoin()
        }

    @Test
    fun rejectsWrongPayloadOnceAndReusesTheBoundedFailureEntry() =
        runBlocking {
            var calls = 0
            val loader = PublicJpegPreviewLoader()
            repeat(3) {
                assertNull(
                    loader.load("alice", "https://images.example/$digest", { true }) { _, maxBytes ->
                        assertEquals(PUBLIC_JPEG_MAX_BYTES.toULong(), maxBytes)
                        calls++
                        "<html>not a JPEG</html>".toByteArray()
                    },
                )
            }
            assertEquals(1, calls)
        }

    @Test
    fun disabledAndRevokedQueuedRequestsNeverCallTransport() =
        runBlocking {
            val loader = PublicJpegPreviewLoader()
            var calls = 0
            assertNull(
                loader.load("alice", "https://images.example/$digest", { false }) { _, _ ->
                    calls++
                    byteArrayOf()
                },
            )
            assertEquals(0, calls)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first =
                async {
                    loader.load("alice", "https://images.example/$digest", { true }) { _, _ ->
                        started.complete(Unit)
                        release.await()
                        byteArrayOf()
                    }
                }
            started.await()
            var allowed = true
            val second =
                async {
                    loader.load("bob", "https://images.example/$digest", { allowed }) { _, _ ->
                        calls++
                        byteArrayOf()
                    }
                }
            allowed = false
            release.complete(Unit)
            first.await()
            assertNull(second.await())
            assertEquals(0, calls)
        }

    @Test
    fun revokedAcquisitionDoesNotPoisonTheFailureCache() =
        runBlocking {
            val loader = PublicJpegPreviewLoader()
            var allowed = true
            var calls = 0
            assertNull(
                loader.load("alice", "https://images.example/$digest", { allowed }) { _, _ ->
                    calls++
                    allowed = false
                    byteArrayOf()
                },
            )
            allowed = true
            assertNull(
                loader.load("alice", "https://images.example/$digest", { allowed }) { _, _ ->
                    calls++
                    byteArrayOf()
                },
            )
            assertEquals(2, calls)
        }

    @Test
    fun removedAccountCannotBeReenabledByALateConsentWrite() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context
                .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val present = mutableSetOf("alice", "bob")
            val preferences = publicJpegPreviewPreferences(context) { it in present }
            preferences.retainAccounts(present)
            assertTrue(preferences.setEnabled("alice", true))
            present -= "alice"
            preferences.retainAccounts(present)
            assertFalse(preferences.setEnabled("alice", true))
            assertFalse(preferences.enabled("alice"))
            assertFalse(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
            assertEquals(emptySet<String>(), preferences.retainAccounts(present))
            // Re-importing the key publishes the account again; consent starts off and can be granted.
            present += "alice"
            assertFalse(preferences.enabled("alice"))
            assertTrue(preferences.setEnabled("alice", true))
        }

    /** A target-specific wipe keeps both the live and the persisted preview consent of a surviving profile. */
    @Test
    fun inactiveWipeOnlyRevokesItsOwnPreviewChoice() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val preferences = publicJpegPreviewPreferences(context) { true }
            assertTrue(preferences.setEnabled("survivor", true))
            assertTrue(preferences.setEnabled("removed", true))
            preferences.removeAccount("removed")
            assertTrue(preferences.enabled("survivor"))
            val reopened = publicJpegPreviewPreferences(context) { true }
            assertTrue(reopened.enabled("survivor"))
            assertFalse(reopened.enabled("removed"))
        }

    /** Accounts published after a wipe's retention pass can change their setting (#3623). */
    @Test
    fun accountAddedAfterRetentionCanEnablePreviews() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context
                .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val present = mutableSetOf("bob")
            val preferences = publicJpegPreviewPreferences(context) { it in present }
            preferences.retainAccounts(present)
            present += "carol"
            assertTrue(preferences.setEnabled("carol", true))
            assertTrue(publicJpegPreviewPreferences(context) { true }.enabled("carol"))
        }

    @Test
    fun queuedEnableCannotUndoNewerConsentIntents() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            for (intent in listOf("revoke", "disable", "remove-and-readd")) {
                context
                    .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
                val present = mutableSetOf("alice", "bob")
                val preferences = publicJpegPreviewPreferences(context) { it in present }
                val pending =
                    synchronized(preferences) {
                        val enable =
                            async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                preferences.setEnabled("alice", true)
                            }
                        // Both IO writers wait while the newer intent is recorded on the same real monitor.
                        val disable =
                            when (intent) {
                                "disable" ->
                                    async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                        preferences.setEnabled("alice", false)
                                    }
                                "remove-and-readd" -> {
                                    present -= "alice"
                                    preferences.retainAccounts(present)
                                    present += "alice"
                                    null
                                }
                                else -> {
                                    preferences.revoke("alice")
                                    null
                                }
                            }
                        enable to disable
                    }
                assertFalse(pending.first.await())
                pending.second?.let { assertTrue(it.await()) }
                assertFalse(preferences.enabled("alice"))
                assertFalse(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
            }
        }

    @Test
    fun revocationUpdatesPreferencesWithoutTheScreenCoroutine() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context
                .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val present = mutableSetOf("alice")
            val preferences = publicJpegPreviewPreferences(context) { it in present }
            assertTrue(preferences.setEnabled("alice", true))
            preferences.revoke("alice")
            // No setEnabled(false): leaving the screen may cancel that coroutine before it starts.
            assertFalse(preferences.enabled("alice"))
            assertFalse(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
            present.clear()
            preferences.retainAccounts(present)
            preferences.revoke("alice")
            assertFalse(preferences.state.value.containsKey("alice"))
            val stored = context.getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
            assertFalse(stored.contains("alice"))
        }

    @Test
    fun consentIsAccountScopedDurableAndDefaultsOff() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context
                .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val preferences = publicJpegPreviewPreferences(context) { true }
            assertFalse(preferences.enabled("alice"))
            assertTrue(preferences.setEnabled("alice", true))
            assertTrue(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
            assertFalse(preferences.enabled("bob"))
            assertTrue(preferences.setEnabled("alice", false))
            assertFalse(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
        }

    /** Cancelling the caller before IO runs must not drop a started opt-in or leak its saving flag (#5264). */
    @Test
    fun cancelledCallerBeforeIoStillPersistsStartedOptIn() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            for (fileName in listOf(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, REMOTE_GIPHY_AUTO_LOAD_PREFERENCES_NAME)) {
                context
                    .getSharedPreferences(fileName, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .commit()
                val preferences = PerAccountConsentPreferences(context, fileName) { true }
                val job =
                    synchronized(preferences) {
                        val started =
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                preferences.setEnabled("alice", true)
                            }
                        assertTrue("alice" in preferences.savingAccounts.value)
                        // Cancel before releasing the monitor so the IO commit has not started yet.
                        started.cancel()
                        started
                    }
                job.join()
                assertTrue(preferences.enabled("alice"))
                assertTrue(PerAccountConsentPreferences(context, fileName) { true }.enabled("alice"))
                assertFalse("alice" in preferences.savingAccounts.value)
            }
        }
}
