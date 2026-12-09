package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.ui.common.ANIMATED_PROFILE_AVATAR_TAG
import dev.ipf.whitenoise.android.ui.common.GroupAvatar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * MarmotKit 0.10.1 stores avatars durably. A row whose asset bytes are already decoded draws them on the
 * first frame instead of initials or a URL fetch; a row without a durable asset keeps the seeded fallback.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class DurableAvatarScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Leaves no decoded bytes behind for other screenshot fixtures. */
    @After fun clearLoader() = AvatarImageLoader.clear()

    /** The durable asset's decoded bytes render beside a row that has none. */
    @Test fun durableAvatarDrawsFromTheStoredBytes() {
        val appState = appState()
        val asset = asset()
        val key = requireNotNull(asset.cacheKey(ACCOUNT_REF))
        assertNotNull(AvatarImageLoader.decodeAndCache(key, solidPng(), AvatarImageLoader.currentCacheLifetime()))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Row(Modifier.padding(16.dp).testTag(TAG)) {
                        GroupAvatar(
                            appState = appState,
                            group = group(),
                            title = GROUP_NAME,
                            seed = GROUP_ID,
                            size = 56.dp,
                            durableAvatar = asset,
                        )
                        Box(Modifier.padding(start = 16.dp)) {
                            GroupAvatar(
                                appState = appState,
                                group = group(),
                                title = GROUP_NAME,
                                seed = GROUP_ID,
                                size = 56.dp,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/chat_row_durable_avatar_light.png")
    }

    /** A stored GIF remains a first-frame picture for both person and group rows. */
    @Test fun storedGifRemainsStillForPersonAndGroupRows() {
        val appState = appState()
        val asset = asset()
        val key = requireNotNull(asset.cacheKey(ACCOUNT_REF))
        val gif = twoFrameGif()
        val firstFrame = BitmapFactory.decodeByteArray(gif, 0, gif.size).asImageBitmap()
        AvatarImageLoader.putCachedAnimated(key, firstFrame, gif)
        var personPicture by mutableStateOf(false)
        composeRule.setContent {
            GroupAvatar(
                appState = appState,
                group = group(),
                title = GROUP_NAME,
                seed = GROUP_ID,
                size = 56.dp,
                durableAvatar = asset,
                durableAvatarIsPersonPicture = personPicture,
            )
        }
        composeRule.onNodeWithTag(ANIMATED_PROFILE_AVATAR_TAG).assertDoesNotExist()
        personPicture = true
        composeRule.onNodeWithTag(ANIMATED_PROFILE_AVATAR_TAG).assertDoesNotExist()
    }

    private fun solidPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(0x1E, 0x88, 0xE5))
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun asset() =
        AvatarAssetFfi(
            target = "target-1",
            reference = "ref-1",
            availability = AvatarAvailabilityFfi.READY,
            acquisition = AvatarAcquisitionStateFfi.IDLE,
            contentRevision = 1uL,
            byteCount = 1_024uL,
        )

    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(EmptyDraftPersistence()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private fun group() =
        ShotsFixtures
            .group(
                groupIdHex = GROUP_ID,
                name = GROUP_NAME,
                admins = listOf(ACCOUNT_ID),
                nostrGroupIdHex = "03".repeat(32),
            ).copy(
                profilePresent = true,
            )

    private class EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val TAG = "durable-avatar"
        const val ACCOUNT_REF = "personal"
        const val GROUP_NAME = "Durable avatar room"
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
