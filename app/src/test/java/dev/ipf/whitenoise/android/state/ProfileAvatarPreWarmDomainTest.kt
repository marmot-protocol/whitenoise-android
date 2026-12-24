package dev.ipf.whitenoise.android.state

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A profile picture warmed for one account decodes in that account's public-profile worker. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileAvatarPreWarmDomainTest {
    /** A warm named for its own account decodes in that account's profiles even while another is active. */
    @Test
    fun aWarmNamedForItsOwnAccountDecodesInThatAccountsWorker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = WhiteNoiseAppState(context, DraftStore(StateBNoDrafts), { null }, emptyList(), ACTIVE_ACCOUNT)
        app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = OWNER_ACCOUNT)
        app.profiles.seedPresentationForTest(
            PROFILE_ID,
            ProfilePresentation(displayName = null, avatarUrl = PICTURE_URL),
        )
        val decoded = CopyOnWriteArrayList<MediaTrustDomain>()
        val firstDecode = CountDownLatch(1)
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                /** Records the domain each decode declares, then decodes in process. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    decoded += MediaTrustScope.current()
                    firstDecode.countDown()
                    return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                }
            },
        )
        AvatarImageLoader.attachProfileImageFetcher { _, _ -> Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64) }
        try {
            val owner = MediaTrustDomain.publicProfiles(OWNER_ACCOUNT)
            app.preWarmProfileAvatar(PROFILE_ID, owner)
            assertTrue("the warm decoded the picture", firstDecode.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(setOf(owner), decoded.toSet())
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        }
    }

    private companion object {
        const val ACTIVE_ACCOUNT = "account-b"
        const val OWNER_ACCOUNT = "account-a"
        const val PROFILE_ID = "c3c3c3"
        const val PICTURE_URL = "https://profiles.example/prewarm-domain.png"
        const val WAIT_SECONDS = 5L
        const val ONE_PIXEL_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    }
}
