package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.GroupImageDraftProcessor
import dev.ipf.whitenoise.android.media.ImageUploadPreparationException
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.REMOTE_PROFILE_IMAGE_MAX_BYTES
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class ProfileImageFetchTest {
    /** Keep the process-wide loader isolated across fetch scenarios. */
    @After
    fun reset() {
        AvatarImageLoader.resetProfileImageFetcherForTests()
        AvatarImageLoader.clear()
    }

    private companion object {
        const val ONE_PIXEL_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    }

    /** The same public image fits the tapped viewer but exceeds the image draft budget. */
    @Test
    fun publicImageReadsRespectTheViewerAndDraftLimits() {
        val url = "https://images.example/picture.jpg"
        val viewerLimit = bannerRequest(url, 800, MediaTrustDomain.Unique).maxBytes
        val image = ByteArray(REMOTE_PROFILE_IMAGE_MAX_BYTES + 1)
        val transport = imageResponse(image)
        assertArrayEquals(image, GroupImageDraftProcessor.fetchRemoteImage(url, viewerLimit, transport).second)
        assertThrows(ImageUploadPreparationException.DownloadFailed::class.java) {
            GroupImageDraftProcessor.fetchRemoteImage(url, dependencies = transport)
        }
        assertThrows(ImageUploadPreparationException.DownloadFailed::class.java) {
            GroupImageDraftProcessor.fetchRemoteImage(url, viewerLimit, imageResponse(ByteArray(viewerLimit + 1)))
        }
    }

    /** An unknown body length exercises the bounded stream read without a live network. */
    private fun imageResponse(body: ByteArray) =
        SafeHttpsGetDependencies(
            resolve = { arrayOf(InetAddress.getByName("8.8.8.8")) },
            openPinnedConnection = { request ->
                object : HttpURLConnection(request.parsed) {
                    override fun connect() = Unit

                    override fun disconnect() = Unit

                    override fun usingProxy(): Boolean = false

                    override fun getResponseCode(): Int = HTTP_OK

                    override fun getInputStream(): InputStream = body.inputStream()
                }
            },
        )

    /** A legacy thumbnail can join its availability probe without collapsing attributed profile lookups. */
    @Test
    fun onlyPublicGroupUrlsIgnoreTheDisplaySeed() {
        val probe = avatarRequest("https://images.example/avatar.jpg", MediaTrustDomain.Unique).copy(publicUrl = true)
        assertEquals(probe.flight, probe.copy(owner = "group").flight)
        val profile = probe.copy(domain = MediaTrustDomain.publicProfiles("account"), owner = "peer")
        assertTrue(!profile.usePublicUrl)
        assertTrue(profile.flight != profile.copy(owner = "someone-else").flight)
        assertTrue(profile.flight != probe.flight)
    }

    /** Two viewers can load one URL concurrently even when MDK refuses the first viewer. */
    @Test
    fun deniedProfileRequestCannotCaptureOtherViewers() =
        runBlocking {
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
            val url = "https://profiles.example/same-owner.png"
            AvatarImageLoader.attachScopedFetcher { viewer, _, _, _, _ ->
                if (viewer == "first") {
                    started.complete(Unit)
                    resume.await()
                    null
                } else {
                    Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
                }
            }
            val first =
                async {
                    AvatarImageLoader.load(url, MediaTrustDomain.publicProfiles("first"), "peer")
                }
            try {
                withTimeout(5_000L) {
                    started.await()
                    val second = MediaTrustDomain.publicProfiles("second")
                    assertNotNull(AvatarImageLoader.load(url, second, "peer"))
                }
            } finally {
                resume.complete(Unit)
            }
            assertNull(first.await())
        }

    /** A refusal is scoped to the viewing account and cannot become a cached network failure. */
    @Test
    fun blockedViewerDoesNotPreventAnotherViewerFromLoadingTheSameUrl() =
        runTest {
            val calls = mutableListOf<Pair<String, String>>()
            val source = "https://example.org/picture"
            val fetch =
                scopedProfileFetcher { viewer, owner, url, cap ->
                    calls.add(viewer to owner)
                    assertEquals(source, url)
                    assertEquals(100uL, cap)
                    if (viewer == "blocked") throw MarmotKitException.HeldForBlockedAccount()
                    byteArrayOf(1)
                }
            assertNull(fetch(null, "peer", source, 100uL, false))
            assertNull(fetch("allowed", null, source, 100uL, false))
            assertNull(fetch("blocked", "peer", source, 100uL, false))
            assertArrayEquals(byteArrayOf(1), fetch("allowed", "peer", source, 100uL, false))
            assertEquals(listOf("blocked" to "peer", "allowed" to "peer"), calls)
        }
}
